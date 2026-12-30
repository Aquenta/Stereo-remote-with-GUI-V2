package com.example.stereoremote

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh

/** Typical lowpass an MP3/AAC encoder applies at a given bitrate (tells us where the missing highs begin). */
fun cutoffForBitrate(bps: Int): Double = when {
    bps <= 0 -> 16000.0          // unknown: assume the very common 128 kbps case
    bps <= 64000 -> 11000.0
    bps <= 96000 -> 14500.0
    bps <= 128000 -> 16000.0
    bps <= 160000 -> 17500.0
    bps <= 192000 -> 18500.0
    bps <= 256000 -> 19500.0
    else -> 20000.0
}

private class Biquad(highPass: Boolean, fc: Double, fs: Double, q: Double) {
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double
    private var z1 = 0.0
    private var z2 = 0.0

    init {
        val w0 = 2.0 * PI * fc / fs
        val c = cos(w0)
        val al = sin(w0) / (2.0 * q)
        val a0 = 1.0 + al
        if (highPass) {
            b0 = (1.0 + c) / 2.0 / a0
            b1 = -(1.0 + c) / a0
            b2 = (1.0 + c) / 2.0 / a0
        } else {
            b0 = (1.0 - c) / 2.0 / a0
            b1 = (1.0 - c) / a0
            b2 = (1.0 - c) / 2.0 / a0
        }
        a1 = -2.0 * c / a0
        a2 = (1.0 - al) / a0
    }

    fun p(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }
}

/**
 * High-frequency regeneration for one channel.
 * Takes the 5-8 kHz band, normalises it by its own envelope, cubes it (a cube generates only a clean
 * 3rd harmonic, so there is no aliasing mess), keeps only what lands above the encoder's cutoff
 * with a 6th-order high-pass, rolls off the very top, and scales it back by the envelope so the
 * regenerated "air" follows the music's dynamics (silence stays silent).
 */
private class Band(fs: Double, cutoff: Double) {
    private val bp1 = Biquad(true, maxOf(3500.0, cutoff / 3.0), fs, 0.7071)
    private val bp2 = Biquad(false, minOf(8000.0, 0.18 * fs), fs, 0.7071)
    private val qs = doubleArrayOf(0.5176, 0.7071, 1.9319)
    private val corner = minOf(cutoff * 0.96, 0.45 * fs)
    private val post = Array(3) { Biquad(true, corner, fs, qs[it]) }
    private val top = Biquad(false, minOf(19000.0, 0.43 * fs), fs, 0.7071)
    private val atk = 1.0 - exp(-1.0 / (fs * 0.0003))
    private val rel = 1.0 - exp(-1.0 / (fs * 0.02))
    private var env = 0.0

    fun excite(x: Double): Double {
        val xb = bp2.p(bp1.p(x))
        val a = abs(xb)
        env += (a - env) * (if (a > env) atk else rel)
        if (env < 1e-9) env = 0.0
        var u = xb / (env + 1e-4)
        if (u > 1.0) u = 1.0 else if (u < -1.0) u = -1.0
        var h = u * u * u
        for (b in post) h = b.p(h)
        return top.p(h) * env
    }
}

/**
 * MP3 restoration chain (interleaved stereo float in, dithered 16-bit out):
 *  1. HF regeneration above the encoder's lowpass (per channel)
 *  2. gentle mid/side widening (low-bitrate joint stereo collapses the sides)
 *  3. soft-knee limiter so the added energy can never clip
 *  4. TPDF dither on the way down to 16 bit
 */
class Restorer(fs: Int, level: Int, cutoffHz: Double) {
    private val gain = when (level) { 1 -> 0.35; 2 -> 0.7; else -> 1.2 }
    private val width = when (level) { 1 -> 1.04; 2 -> 1.08; else -> 1.12 }
    private val on = fs >= 40000 && cutoffHz < 19500.0
    private val left = Band(fs.toDouble(), cutoffHz)
    private val right = Band(fs.toDouble(), cutoffHz)
    private var seed = 12345
    private val bypass = level <= 0

    private fun rnd(): Float {
        seed = seed * 1664525 + 1013904223
        return (seed ushr 8) / 16777216f
    }

    private fun limit(x: Double): Double {
        val ax = abs(x)
        if (ax <= 0.9) return x
        val o = 0.9 + 0.1 * tanh((ax - 0.9) / 0.1)
        return if (x < 0.0) -o else o
    }

    private fun quant(x: Double): Short {
        val v = Math.round(x * 32767.0 + (rnd() - rnd())).toInt()
        return v.coerceIn(-32768, 32767).toShort()
    }

    fun process(inp: FloatArray, frames: Int, out: ShortArray) {
        if (bypass) { // restoration off: exact, untouched conversion
            for (k in 0 until frames * 2) out[k] = Math.round(inp[k] * 32768f).coerceIn(-32768, 32767).toShort()
            return
        }
        for (i in 0 until frames) {
            var a = inp[2 * i].toDouble()
            var b = inp[2 * i + 1].toDouble()
            if (on) {
                a += left.excite(a) * gain
                b += right.excite(b) * gain
            }
            val m = (a + b) * 0.5
            val s = (a - b) * 0.5 * width
            out[2 * i] = quant(limit(m + s))
            out[2 * i + 1] = quant(limit(m - s))
        }
    }
}
