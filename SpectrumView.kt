package com.example.stereoremote

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View

/** 10-band analyzer drawn like a vacuum fluorescent display: glowing aqua segments, amber peak zone, ghost segments, glass mesh. */
class SpectrumView(ctx: Context) : View(ctx) {
    private val bands = 10
    var rows = 16
        set(v) { field = v.coerceIn(8, 48); invalidate() }
    private val labels = arrayOf("31", "63", "125", "250", "500", "1K", "2K", "4K", "8K", "16K")

    private val target = FloatArray(bands)
    private val level = FloatArray(bands)
    private val peak = FloatArray(bands)
    private val hold = LongArray(bands)
    private var last = 0L
    private var lastData = 0L

    /** Settings from the analyzer template. */
    var holdMs = 1500L          // how long a peak marker stays
    var fallSteps = 24f         // segments per second that bars and peaks fall
    var sensDb = 0f             // shifts every reading up or down

    /** Small message shown on the glass (e.g. "ANALYZER OFF"). */
    var note: String? = null
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    private val aqua = Color.rgb(120, 255, 232)
    private val amber = Color.rgb(255, 176, 64)
    private val ghost = Color.rgb(10, 38, 34)
    private val ghostAmber = Color.rgb(40, 28, 12)

    private val lit = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { maskFilter = BlurMaskFilter(7f * d, BlurMaskFilter.Blur.NORMAL) }
    private val off = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        textSize = 9f * d
        color = Color.rgb(54, 170, 150)
    }
    private val glass = Paint()
    private val mesh = Paint().apply { color = Color.argb(70, 0, 0, 0); strokeWidth = 1f }
    private var meshLines = FloatArray(0)
    private val seg = RectF()

    init { setLayerType(LAYER_TYPE_SOFTWARE, null) }

    fun setLevels(v: IntArray) {
        for (i in 0 until bands) {
            val raw = v.getOrElse(i) { 0 }
            target[i] = (if (raw == 0) 0f else (raw + sensDb * 100f / 70f) / 100f).coerceIn(0f, 1f)
        }
        lastData = SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        glass.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), Color.rgb(4, 14, 13), Color.rgb(1, 6, 6), Shader.TileMode.CLAMP)
        // fine anode-mesh over the whole glass
        val step = 3f * d
        val lines = ArrayList<Float>()
        var x = 0f
        while (x < w) { lines.add(x); lines.add(0f); lines.add(x); lines.add(h.toFloat()); x += step }
        var y = 0f
        while (y < h) { lines.add(0f); lines.add(y); lines.add(w.toFloat()); lines.add(y); y += step }
        meshLines = lines.toFloatArray()
    }

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (last == 0L) 16L else (now - last).coerceIn(1L, 100L)
        last = now
        if (now - lastData > 1500) for (i in 0 until bands) target[i] = 0f

        var moving = false
        val fall = dt * fallSteps / rows / 1000f
        for (i in 0 until bands) {
            level[i] = if (target[i] >= level[i]) target[i] else maxOf(target[i], level[i] - fall)
            if (level[i] >= peak[i]) {
                peak[i] = level[i]
                hold[i] = now + holdMs
            } else if (now > hold[i]) {
                peak[i] = maxOf(level[i], peak[i] - fall)
            }
            if (level[i] > 0.002f || peak[i] > 0.002f) moving = true
        }

        val w = width.toFloat()
        val h = height.toFloat()
        c.drawRoundRect(0f, 0f, w, h, 8f * d, 8f * d, glass)

        val pad = 10f * d
        txt.textSize = (h * 0.055f).coerceIn(9f * d, 18f * d)
        val labelH = txt.textSize * 1.6f
        val areaTop = pad
        val areaBottom = h - labelH - 4f * d
        val bandW = (w - 2 * pad) / bands
        val barW = bandW * 0.74f
        val segH = (areaBottom - areaTop) / rows
        val gap = maxOf(2f, segH * 0.22f)

        for (i in 0 until bands) {
            val x0 = pad + i * bandW + (bandW - barW) / 2f
            val n = (level[i] * rows + 0.5f).toInt().coerceIn(0, rows)
            val pk = (peak[i] * rows).toInt().coerceIn(0, rows)
            for (r in 0 until rows) {
                val bottom = areaBottom - r * segH
                seg.set(x0, bottom - segH + gap, x0 + barW, bottom)
                val hot = r >= rows - maxOf(2, rows / 8)
                val isLit = r < n
                val isPeak = pk >= 1 && r == pk - 1 && !isLit
                if (isLit || isPeak) {
                    val col = if (hot) amber else aqua
                    val bright = if (isPeak) Color.rgb(230, 255, 248) else col
                    glow.color = Color.argb(120, Color.red(col), Color.green(col), Color.blue(col))
                    c.drawRoundRect(seg, 1.5f * d, 1.5f * d, glow)
                    lit.color = bright
                    c.drawRoundRect(seg, 1.5f * d, 1.5f * d, lit)
                } else {
                    off.color = if (hot) ghostAmber else ghost
                    c.drawRoundRect(seg, 1.5f * d, 1.5f * d, off)
                }
            }
            c.drawText(labels[i], pad + i * bandW + bandW / 2f, h - 4f * d, txt)
        }

        note?.let {
            txt.textAlign = Paint.Align.CENTER
            c.drawText(it, w / 2f, areaTop + (areaBottom - areaTop) / 2f, txt)
        }
        c.drawLines(meshLines, mesh)

        if (moving) postInvalidateOnAnimation()
    }
}
