package com.example.stereoremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Runs on the REMOTE phone: mirrors the stereo phone's state to a lock-screen media card. */
class RemoteService : Service() {
    companion object {
        @Volatile var activeHost: String? = null
    }

    private lateinit var session: MediaSession
    private val h = Handler(Looper.getMainLooper())
    private var host = ""
    private var running = false
    private var playing = false
    private var metaKey = ""
    private var shownKey = ""
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("remote", "Remote control", NotificationManager.IMPORTANCE_LOW))
        session = MediaSession(this, "StereoRemote")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() = cmd("/play")
            override fun onPause() = cmd("/pause")
            override fun onSkipToNext() = cmd("/next")
            override fun onSkipToPrevious() = cmd("/prev")
            override fun onSeekTo(pos: Long) = cmd("/seek?pos=$pos")
        })
        session.isActive = true

        val n = notif("Connecting…", "", false)
        if (Build.VERSION.SDK_INT >= 29) startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(2, n)

        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "stereo:remote").apply { acquire() }
        @Suppress("DEPRECATION")
        wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "stereo:remotewifi").apply { acquire() }
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        when (i?.action) {
            "prev" -> cmd("/prev")
            "next" -> cmd("/next")
            "toggle" -> cmd(if (playing) "/pause" else "/play")
            "stop" -> stopSelf()
            else -> {
                i?.getStringExtra("host")?.let { host = it; activeHost = it }
                if (!running) { running = true; loop() }
            }
        }
        return START_NOT_STICKY
    }

    private fun loop() {
        if (!running) return
        pollOnce()
        val pm = getSystemService(PowerManager::class.java)
        h.postDelayed({ loop() }, if (pm.isInteractive) 1000L else 3000L)
    }

    private fun pollOnce() {
        val hh = host
        Thread {
            var j: JSONObject? = null
            try {
                val c = URL("http://$hh:$PORT/status").openConnection() as HttpURLConnection
                c.connectTimeout = 2000; c.readTimeout = 4000
                j = JSONObject(c.inputStream.bufferedReader().readText())
            } catch (e: Exception) { }
            val result = j
            h.post { update(result) }
        }.start()
    }

    private fun cmd(path: String) {
        val hh = host
        Thread {
            try {
                val c = URL("http://$hh:$PORT$path").openConnection() as HttpURLConnection
                c.connectTimeout = 2000; c.readTimeout = 4000
                c.inputStream.readBytes()
            } catch (e: Exception) { }
        }.start()
        h.postDelayed({ pollOnce() }, 400)
    }

    private fun update(j: JSONObject?) {
        if (!running) return
        var title = "Cannot reach player"
        var artist = ""
        var dur = 0L
        var pos = 0L
        if (j != null && !j.has("error")) {
            playing = j.optBoolean("playing")
            title = j.optString("title").ifEmpty { "Nothing playing" }
            artist = j.optString("artist")
            dur = j.optLong("dur")
            pos = j.optLong("pos")
        } else {
            playing = false
        }

        val mk = "$title|$artist|$dur"
        if (mk != metaKey) {
            metaKey = mk
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, dur)
                    .build()
            )
        }
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO
                )
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, pos, 1f)
                .build()
        )

        val nk = "$title|$artist|$playing"
        if (nk != shownKey) {
            shownKey = nk
            getSystemService(NotificationManager::class.java).notify(2, notif(title, artist, playing))
        }
    }

    private fun notif(title: String, artist: String, playing: Boolean): Notification {
        fun act(icon: Int, label: String, a: String) = Notification.Action.Builder(
            Icon.createWithResource(this, icon), label,
            PendingIntent.getService(
                this, a.hashCode(), Intent(this, RemoteService::class.java).setAction(a),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        ).build()

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, "remote")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(artist)
            .setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(act(android.R.drawable.ic_media_previous, "Previous", "prev"))
            .addAction(
                act(
                    if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                    if (playing) "Pause" else "Play", "toggle"
                )
            )
            .addAction(act(android.R.drawable.ic_media_next, "Next", "next"))
            .addAction(act(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", "stop"))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    override fun onDestroy() {
        running = false
        activeHost = null
        h.removeCallbacksAndMessages(null)
        session.release()
        wake?.release()
        wifi?.release()
        super.onDestroy()
    }
}
