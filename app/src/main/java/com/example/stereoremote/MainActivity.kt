package com.example.stereoremote

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.WindowManager
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.ArrayDeque

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private var screen = "home"
    private var host = ""
    private var polling = false
    private var pollGen = 0
    private var anaSw: Switch? = null
    private var swBusy = false
    private var tickN = 0
    private val anaTick = object : Runnable {
        override fun run() { playerAnalyzerTick(); ui.postDelayed(this, 40) }
    }
    private var dragging = false
    private var playing = false
    private var external = false
    private var lastTitle = ""
    private var modeBtn: Button? = null
    private var dspBtn: Button? = null
    private var dsp = 0
    private var anaBtn: Button? = null
    private var ana = false
    private var anaShown = false
    private var vfd: SpectrumView? = null
    @Volatile private var specGen = 0
    private var reloadTracks: (() -> Unit)? = null

    private lateinit var nsd: NsdManager
    private var discovery: NsdManager.DiscoveryListener? = null
    private val found = mutableListOf<Pair<String, String>>()
    private val resolveQ = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var adapter: ArrayAdapter<String>? = null

    private var titleTv: TextView? = null
    private var seek: SeekBar? = null
    private var vol: SeekBar? = null
    private var playBtn: Button? = null

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    private fun root(): LinearLayout {
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(32), dp(16), dp(16))
        }
        l.addView(
            TextView(this).apply {
                text = "Created by Amilcar\nPowered by Tio Claudio\nv1.3 analyzer build"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(0xFF666666.toInt())
                setPadding(0, 0, 0, dp(8))
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        setContentView(l)
        return l
    }
    private fun label(t: String, size: Float = 16f) = TextView(this).apply { text = t; textSize = size; setPadding(0, dp(8), 0, dp(8)) }
    private fun btn(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() } }

    override fun onCreate(b: android.os.Bundle?) {
        super.onCreate(b)
        val active = RemoteService.activeHost
        if (active != null) { host = active; showControls() } else showHome()
    }

    override fun onDestroy() { Shared.analyzerShown = false; stopAll(); super.onDestroy() }
    override fun onPause() { stopSpectrum(); ui.removeCallbacks(anaTick); super.onPause() }
    override fun onResume() {
        super.onResume()
        if (screen == "analyzer") startSpectrum()
        ui.post(anaTick)
    }
    @Deprecated("") override fun onBackPressed() {
        if (screen == "pana") { Shared.service?.setAnalyzer(false); return }
        if (screen == "analyzer") { showControls(); return }
        if (screen == "controls") stopService(Intent(this, RemoteService::class.java))
        if (screen != "home") showHome() else super.onBackPressed()
    }

    private fun stopAll() { polling = false; stopSpectrum(); stopDiscovery() }

    // ---------- Home ----------
    private fun showHome() {
        stopAll(); screen = "home"
        val r = root()
        r.addView(label("Stereo Remote", 26f))
        r.addView(btn("This phone is the PLAYER (on the stereo)") { showPlayer() })
        r.addView(btn("This phone is the REMOTE") { showRemoteSetup() })
    }

    // ---------- Player mode ----------
    private fun showPlayer() {
        screen = "player"
        val r = root()
        r.addView(label("Player mode", 24f))
        r.addView(label("Address: ${localIp()}:$PORT\nMusic keeps playing with the screen off. Keep this phone plugged in and on Wi-Fi."))
        r.addView(btn("Allow background running (battery)") {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        })
        r.addView(btn("Allow display over other apps (lets the remote open the analyzer)") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        r.addView(label("To control VLC or another music app instead of the built-in player:"))
        r.addView(btn("1) Allow restricted settings (Android 13+)") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })
        r.addView(btn("2) Grant Notification access") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        r.addView(btn("Reload built-in music library") { restartPlayer() })
        r.addView(btn("Stop player") { stopService(Intent(this, PlayerService::class.java)); showHome() })
        val need = if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        if (need.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) requestPermissions(need, 1)
        else startPlayer()
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, g: IntArray) {
        super.onRequestPermissionsResult(c, p, g)
        if (screen == "player") startPlayer()
    }

    private fun startPlayer() = startForegroundService(Intent(this, PlayerService::class.java))
    private fun restartPlayer() {
        stopService(Intent(this, PlayerService::class.java))
        ui.postDelayed({ startPlayer() }, 500)
    }

    private fun localIp(): String =
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }?.hostAddress ?: "?"

    // ---------- Remote: find player ----------
    private fun showRemoteSetup() {
        screen = "setup"
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        val r = root()
        r.addView(label("Remote mode", 24f))
        r.addView(label("Searching for players on Wi-Fi… tap one to connect:"))
        val lv = ListView(this)
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        lv.adapter = adapter
        lv.setOnItemClickListener { _, _, i, _ -> connect(found[i].second) }
        r.addView(lv, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val et = EditText(this).apply {
            hint = "or type IP, e.g. 192.168.1.50"
            setText(getSharedPreferences("p", 0).getString("host", ""))
        }
        r.addView(et)
        r.addView(btn("Connect to this IP") { connect(et.text.toString().trim()) })
        found.clear()
        startDiscovery()
    }

    private fun connect(ip: String) {
        if (ip.isEmpty()) return
        host = ip
        getSharedPreferences("p", 0).edit().putString("host", ip).apply()
        stopDiscovery()
        startForegroundService(Intent(this, RemoteService::class.java).putExtra("host", host))
        showControls()
    }

    private fun refreshList() {
        adapter?.clear()
        adapter?.addAll(found.map { "${it.first}  (${it.second})" })
    }

    private fun startDiscovery() {
        nsd = getSystemService(NsdManager::class.java)
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onServiceFound(s: NsdServiceInfo) { synchronized(resolveQ) { resolveQ.add(s) }; resolveNext() }
            override fun onServiceLost(s: NsdServiceInfo) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onDiscoveryStopped(t: String) {}
        }
        discovery = l
        nsd.discoverServices(SVC_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
    }

    private fun stopDiscovery() {
        val l = discovery ?: return
        try { nsd.stopServiceDiscovery(l) } catch (e: Exception) {}
        discovery = null
    }

    private fun resolveNext() {
        val s: NsdServiceInfo? = synchronized(resolveQ) {
            if (resolving) null else resolveQ.poll()?.also { resolving = true }
        }
        if (s == null) return
        @Suppress("DEPRECATION")
        nsd.resolveService(s, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, e: Int) = resolved()
            override fun onServiceResolved(i: NsdServiceInfo) {
                val ip = i.host?.hostAddress ?: ""
                ui.post { if (ip.isNotEmpty() && found.none { it.second == ip }) { found.add(i.serviceName to ip); refreshList() } }
                resolved()
            }
        })
    }

    private fun resolved() { synchronized(resolveQ) { resolving = false }; resolveNext() }

    // ---------- Remote: controls ----------
    private fun showControls() {
        screen = "controls"
        stopSpectrum()
        vfd = null
        val r = root()
        titleTv = label("Connecting…", 20f).also { r.addView(it) }
        val mb = btn("Source") { http("/mode?external=${if (external) 0 else 1}") { reloadTracks?.invoke() } }
        val db = btn("Restore") { http("/dsp?level=${(dsp + 1) % 4}") }
        val sp = btn("Analyzer") { http("/analyzer?on=${if (ana) 0 else 1}") }
        val opts = LinearLayout(this)
        for (b in listOf(mb, db, sp)) {
            b.textSize = 11f
            b.isAllCaps = false
            opts.addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        r.addView(opts)
        r.addView(btn("Analyzer settings") { showAnalyzerSetup() })
        modeBtn = mb
        dspBtn = db
        anaBtn = sp

        seek = SeekBar(this).also { sb ->
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) {}
                override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(s: SeekBar) { dragging = false; http("/seek?pos=${s.progress}") }
            })
            r.addView(sb)
        }

        val row = LinearLayout(this)
        row.addView(btn("⏮") { http("/prev") }, LinearLayout.LayoutParams(0, dp(64), 1f))
        val pb = btn("▶") { http(if (playing) "/pause" else "/play") }
        playBtn = pb
        row.addView(pb, LinearLayout.LayoutParams(0, dp(64), 1f))
        row.addView(btn("⏭") { http("/next") }, LinearLayout.LayoutParams(0, dp(64), 1f))
        r.addView(row)

        r.addView(label("Volume"))
        vol = SeekBar(this).also { sb ->
            sb.max = 100
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) {}
                override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(s: SeekBar) { dragging = false; http("/volume?level=${s.progress}") }
            })
            r.addView(sb)
        }

        val lv = ListView(this)
        val ad = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        lv.adapter = ad
        lv.setOnItemClickListener { _, _, i, _ -> http("/playtrack?i=$i") }
        r.addView(lv, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        reloadTracks = {
            http("/tracks") { t ->
                val a = JSONArray(t)
                ad.clear()
                ad.addAll((0 until a.length()).map { val o = a.getJSONObject(it); "${it + 1}. ${o.getString("title")} — ${o.getString("artist")}" })
            }
        }
        reloadTracks?.invoke()
        polling = true
        poll(++pollGen)
        pushAnalyzerSettings()
    }

    private fun poll(g: Int) {
        if (!polling || g != pollGen) return
        http("/status") { t ->
            val j = JSONObject(t)
            playing = j.getBoolean("playing")
            external = j.optBoolean("external")
            dsp = j.optInt("dsp")
            ana = j.optBoolean("ana")
            anaShown = j.optBoolean("anaShown")
            dspBtn?.text = if (external) "Restore: n/a"
                           else "Restore: " + arrayOf("Off", "Light", "Medium", "Strong")[dsp.coerceIn(0, 3)]
            dspBtn?.alpha = if (external) 0.4f else 1f
            anaBtn?.text = "Analyzer: " + (if (!ana) "OFF" else if (anaShown) "ON" else "ON...")
            anaSw?.let { if (it.isChecked != ana) { swBusy = true; it.isChecked = ana; swBusy = false } }
            val nn = if (external) "NO ANALYSIS FOR OTHER APPS" else null
            if (vfd?.note != nn) vfd?.note = nn
            playBtn?.text = if (playing) "⏸" else "▶"
            modeBtn?.text = if (external) "Source: other app" else "Source: built-in"
            val title = j.getString("title")
            if (external && title != lastTitle) { lastTitle = title; reloadTracks?.invoke() }
            val shown = when {
                external && j.optBoolean("needsAccess") -> "Player phone needs Notification access (see its Player screen)"
                external && j.optBoolean("noSession") -> "No active player. Start music in VLC or your music app on the stereo phone."
                j.getInt("index") < 0 -> "Nothing playing (${j.getInt("count")} tracks)"
                else -> "$title\n${j.getString("artist")}"
            }
            titleTv?.text = shown
            if (!dragging) {
                seek?.max = j.getInt("dur"); seek?.progress = j.getInt("pos")
                vol?.progress = j.getInt("volume")
            }
        }
        ui.postDelayed({ poll(g) }, 1000)
    }

    // ---------- Analyzer: settings (remote) ----------
    private fun applyAnalyzerPrefs(v: SpectrumView) {
        val p = getSharedPreferences("p", 0)
        v.holdMs = p.getInt("hold", 1500).toLong()
        v.fallSteps = p.getInt("fall", 24).toFloat()
        v.sensDb = p.getInt("sens", 0).toFloat()
        v.rangeDb = p.getInt("range", 40).toFloat()
    }

    /** The display runs on the stereo phone, so the settings chosen here are sent over to it. */
    private fun pushAnalyzerSettings() {
        val p = getSharedPreferences("p", 0)
        http("/anaset?hold=${p.getInt("hold", 1500)}&fall=${p.getInt("fall", 24)}&sens=${p.getInt("sens", 0)}&range=${p.getInt("range", 40)}")
    }

    private fun setting(title: String, max: Int, start: Int, fmt: (Int) -> String, onChange: (Int) -> Unit): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
        val tv = TextView(this).apply { textSize = 15f; text = "$title: ${fmt(start)}" }
        val sb = SeekBar(this)
        sb.max = max
        sb.progress = start
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) {
                tv.text = "$title: ${fmt(p)}"
                if (u) onChange(p)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) { pushAnalyzerSettings() }
        })
        box.addView(tv)
        box.addView(sb)
        return box
    }

    private fun showAnalyzerSetup() {
        screen = "analyzer"
        val r = root()
        r.addView(label("Spectrum analyzer", 22f))
        r.addView(label("Runs on the stereo phone: full screen, landscape, 25% brightness, showing the sound that phone is playing."))
        val sw = Switch(this)
        sw.text = "Analyzer on the stereo phone"
        sw.textSize = 16f
        sw.isChecked = ana
        sw.setOnCheckedChangeListener { _, on -> if (!swBusy) http("/analyzer?on=${if (on) 1 else 0}") }
        anaSw = sw
        r.addView(sw)
        val v = SpectrumView(this)
        applyAnalyzerPrefs(v)
        vfd = v
        r.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, dp(150)))
        val prefs = getSharedPreferences("p", 0)
        r.addView(setting("Hold time", 50, prefs.getInt("hold", 1500) / 100, { "%.1f s".format(it / 10.0) }) {
            prefs.edit().putInt("hold", it * 100).apply(); applyAnalyzerPrefs(v)
        })
        r.addView(setting("Fall speed", 76, prefs.getInt("fall", 24) - 4, { "${it + 4} steps/s" }) {
            prefs.edit().putInt("fall", it + 4).apply(); applyAnalyzerPrefs(v)
        })
        r.addView(setting("Sensitivity", 40, prefs.getInt("sens", 0) + 20, { "${if (it > 20) "+" else ""}${it - 20} dB" }) {
            prefs.edit().putInt("sens", it - 20).apply(); applyAnalyzerPrefs(v)
        })
        r.addView(setting("Range", 8, (prefs.getInt("range", 40) - 20) / 5, { "${20 + 5 * it} dB (+/-${(20 + 5 * it) / 2})" }) {
            prefs.edit().putInt("range", 20 + 5 * it).apply(); applyAnalyzerPrefs(v)
        })
        r.addView(btn("Back") { showControls() })
        startSpectrum()
    }

    // ---------- Analyzer: the display on the STEREO phone ----------
    private fun playerAnalyzerTick() {
        val svc = Shared.service ?: return
        if (Shared.analyzerOn && screen != "pana") enterPlayerAnalyzer()
        else if (!Shared.analyzerOn && screen == "pana") exitPlayerAnalyzer()
        if (screen == "pana") {
            val v = vfd ?: return
            val a = IntArray(SpectrumAnalyzer.BANDS)
            svc.bandsNow(a)
            v.setLevels(a)
            val nn = if (svc.isExternal()) "NO ANALYSIS FOR OTHER APPS" else null
            if (v.note != nn) v.note = nn
            if (++tickN % 25 == 0) applyAnalyzerPrefs(v)
        }
    }

    @Suppress("DEPRECATION")
    private fun enterPlayerAnalyzer() {
        screen = "pana"
        Shared.analyzerShown = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val lp = window.attributes
        lp.screenBrightness = 0.25f
        window.attributes = lp
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        else window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        val v = SpectrumView(this)
        applyAnalyzerPrefs(v)
        vfd = v
        v.setOnClickListener { Shared.service?.setAnalyzer(false) }
        setContentView(v)
    }

    @Suppress("DEPRECATION")
    private fun exitPlayerAnalyzer() {
        Shared.analyzerShown = false
        vfd = null
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val lp = window.attributes
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(false); setTurnScreenOn(false) }
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        showPlayer()
    }

    private fun startSpectrum() {
        val gen = ++specGen
        val h = host
        Thread {
            while (gen == specGen) {
                try {
                    val c = URL("http://$h:$PORT/spectrum").openConnection() as HttpURLConnection
                    c.connectTimeout = 1000; c.readTimeout = 1000
                    val a = JSONArray(c.inputStream.bufferedReader().readText())
                    val v = IntArray(SpectrumAnalyzer.BANDS) { a.optInt(it) }
                    ui.post { if (gen == specGen) vfd?.setLevels(v) }
                } catch (e: Exception) {
                    Thread.sleep(400)
                }
                Thread.sleep(35)
            }
        }.start()
    }

    private fun stopSpectrum() { specGen++ }

    private fun http(path: String, cb: ((String) -> Unit)? = null) {
        val h = host
        Thread {
            try {
                val c = URL("http://$h:$PORT$path").openConnection() as HttpURLConnection
                c.connectTimeout = 2000; c.readTimeout = 4000
                val t = c.inputStream.bufferedReader().readText()
                if (cb != null) ui.post { try { cb(t) } catch (e: Exception) {} }
            } catch (e: Exception) {
                ui.post { if (screen == "controls") titleTv?.text = "Cannot reach player at $h" }
            }
        }.start()
    }
}
