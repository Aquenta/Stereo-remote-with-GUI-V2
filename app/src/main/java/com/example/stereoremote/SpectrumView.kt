package com.example.stereoremote

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View

/**
 * Spectrum display copied from the reference picture: black glass, cream horizontal segments (15 rows),
 * floating peak-hold segment, red dotted +/- scales on both sides, 7 bands (63 Hz ... 15 kHz) and a RANGE column.
 */
class SpectrumView(ctx: Context) : View(ctx) {
    private val bands = SpectrumAnalyzer.BANDS
    private val rows = 15
    private val names = arrayOf("63 Hz", "160 Hz", "400 Hz", "1 kHz", "2.5 kHz", "6.3 kHz", "15 kHz")
    private val tiny = arrayOf("63", "160", "400", "1k", "2.5k", "6.3k", "15k")

    private val target = FloatArray(bands)
    private val level = FloatArray(bands)
    private val peak = FloatArray(bands)
    private val hold = LongArray(bands)
    private var last = 0L
    private var lastData = 0L

    /** Settings (hold time, fall speed, sensitivity) + the dB span of the display. */
    var holdMs = 1500L
    var fallSteps = 24f
    var sensDb = 0f
    var rangeDb = 40f

    var note: String? = null
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    private val cream = Color.rgb(244, 242, 214)
    private val ghost = Color.rgb(30, 30, 22)

    private val lit = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cream }
    private val off = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ghost }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        maskFilter = BlurMaskFilter(6f * d, BlurMaskFilter.Blur.NORMAL)
        color = Color.argb(105, 244, 242, 214)
    }
    private val dotGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        maskFilter = BlurMaskFilter(4f * d, BlurMaskFilter.Blur.NORMAL)
        color = Color.argb(150, 255, 45, 85)
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 45, 85) }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        color = Color.WHITE
    }
    private val seg = RectF()

    init { setLayerType(LAYER_TYPE_SOFTWARE, null) }

    /** v = 0..100 per band as delivered by the analyzer (0 = silence, 100 = -10 dB). */
    fun setLevels(v: IntArray) {
        val lowEdge = -32f - rangeDb / 2f   // the "0" mark sits at -32 dB, the scale spans rangeDb around it
        for (i in 0 until bands) {
            val raw = v.getOrElse(i) { 0 }
            target[i] = if (raw <= 0) 0f else (((raw * 0.7f - 80f) + sensDb - lowEdge) / rangeDb).coerceIn(0f, 1f)
        }
        lastData = SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
    }

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (last == 0L) 16L else (now - last).coerceIn(1L, 100L)
        last = now
        if (now - lastData > 1500) for (i in 0 until bands) target[i] = 0f

        val fall = dt * fallSteps / rows / 1000f
        var moving = false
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
        c.drawColor(Color.BLACK)

        val ls = (h * 0.075f).coerceIn(9f * d, 22f * d)       // label size
        txt.textSize = ls
        val top = ls * 0.9f
        val areaH = h - top - ls * 1.9f
        val pitch = areaH / rows
        val segH = pitch * 0.56f
        val left = ls * 4.3f
        val right = w - ls * 4.3f
        val colPitch = (right - left) / (bands + 1)
        val barW = colPitch * 0.76f
        val compact = colPitch < 46f * d
        fun rowY(r: Int) = top + areaH - (r + 0.5f) * pitch

        // red dotted scales + labels
        val half = (rangeDb / 2f).toInt()
        val lx = left - ls * 0.9f
        val rx = right + ls * 0.9f
        txt.textAlign = Paint.Align.RIGHT
        c.drawText("+$half", lx - ls * 0.7f, rowY(rows - 1) + ls * 0.35f, txt)
        c.drawText("0", lx - ls * 0.7f, rowY(7) + ls * 0.35f, txt)
        c.drawText("\u2212$half", lx - ls * 0.7f, rowY(0) + ls * 0.35f, txt)
        txt.textAlign = Paint.Align.LEFT
        c.drawText("+$half", rx + ls * 0.7f, rowY(rows - 1) + ls * 0.35f, txt)
        c.drawText("0", rx + ls * 0.7f, rowY(7) + ls * 0.35f, txt)
        c.drawText("\u2212$half", rx + ls * 0.7f, rowY(0) + ls * 0.35f, txt)
        for (r in 0 until rows) {
            val big = r == 0 || r == 7 || r == rows - 1
            val rad = pitch * (if (big) 0.30f else 0.14f)
            for (x in floatArrayOf(lx, rx)) {
                c.drawCircle(x, rowY(r), rad * 1.9f, dotGlow)
                c.drawCircle(x, rowY(r), rad, dot)
            }
        }

        // the 7 bars
        txt.textAlign = Paint.Align.CENTER
        for (b in 0 until bands) {
            val x0 = left + b * colPitch + (colPitch - barW) / 2f
            val n = (level[b] * rows + 0.5f).toInt().coerceIn(0, rows)
            val pk = (peak[b] * rows + 0.5f).toInt().coerceIn(0, rows)
            if (n > 0) {
                seg.set(x0, rowY(n - 1) - segH / 2f, x0 + barW, rowY(0) + segH / 2f)
                c.drawRoundRect(seg, 2f * d, 2f * d, glow)
            }
            for (r in 0 until rows) {
                val yc = rowY(r)
                seg.set(x0, yc - segH / 2f, x0 + barW, yc + segH / 2f)
                val on = r < n || (pk >= 1 && r == pk - 1)
                c.drawRoundRect(seg, 1f * d, 1f * d, if (on) lit else off)
            }
            c.drawText(if (compact) tiny[b] else names[b], left + b * colPitch + colPitch / 2f, h - ls * 0.5f, txt)
        }

        // RANGE column: four dashed sub-columns, filled up to the selected range (60 dB = full)
        val cx0 = left + bands * colPitch + (colPitch - barW) / 2f
        val sp = barW / 4f
        val litRows = (rangeDb / 60f * rows + 0.5f).toInt().coerceIn(1, rows)
        for (s in 0 until 4) {
            for (r in 0 until rows) {
                val xs = cx0 + s * sp + sp * 0.17f
                seg.set(xs, rowY(r) - segH / 2f, xs + sp * 0.66f, rowY(r) + segH / 2f)
                val on = r < litRows && !(s % 2 == 1 && r % 2 == 1)
                c.drawRoundRect(seg, 1f * d, 1f * d, if (on) lit else off)
            }
        }
        c.drawText(if (compact) "RNG" else "RANGE", left + bands * colPitch + colPitch / 2f, h - ls * 0.5f, txt)

        note?.let { c.drawText(it, w / 2f, top + areaH / 2f, txt) }
        if (moving) postInvalidateOnAnimation()
    }
}
