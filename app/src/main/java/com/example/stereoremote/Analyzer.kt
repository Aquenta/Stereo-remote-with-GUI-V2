package com.example.stereoremote

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/**
 * 7-band spectrum analyzer (63 Hz ... 15 kHz, as on the reference display).
 * Feed it the stereo 16-bit audio that is about to be played; every 1024 frames it reports one
 * reading (10 values, 0..100) together with the frame number it belongs to, so the display can be
 * lined up with what is actually coming out of the speakers.
 */
class SpectrumAnalyzer(private val fs: Int) {
    companion object {
        const val BANDS = 7
        private const val N = 4096
        private const val HOP = 1024
        private val CENTERS = doubleArrayOf(63.0, 160.0, 400.0, 1000.0, 2500.0, 6300.0, 15000.0)
    }

    private val win = DoubleArray(N) { 0.5 - 0.5 * cos(2.0 * PI * it / N) }
    private val winPow = win.sumOf { it * it }
    private val ring = FloatArray(N)
    private val re = DoubleArray(N)
    private val im = DoubleArray(N)
    private val lo = IntArray(BANDS)
    private val hi = IntArray(BANDS)
    private val out = IntArray(BANDS)
    private var pos = 0
    private var filled = 0
    private var sinceHop = 0

    init {
        for (b in 0 until BANDS) {
            val fl = if (b == 0) CENTERS[0] / Math.sqrt(CENTERS[1] / CENTERS[0]) else Math.sqrt(CENTERS[b - 1] * CENTERS[b])
            val fh = if (b == BANDS - 1) fs / 2.0 else Math.sqrt(CENTERS[b] * CENTERS[b + 1])
            val l = Math.ceil(fl * N / fs).toInt().coerceAtLeast(1)
            val h = Math.floor(fh * N / fs).toInt().coerceAtMost(N / 2)
            lo[b] = l
            hi[b] = maxOf(l, h)
        }
    }

    /** startFrame = number of frames that came before this chunk. [sink] gets (end frame, 10 values). */
    fun feed(samples: ShortArray, frames: Int, startFrame: Long, sink: (Long, IntArray) -> Unit) {
        for (i in 0 until frames) {
            ring[pos] = ((samples[2 * i] + samples[2 * i + 1]) * 0.5f) / 32768f
            pos = (pos + 1) % N
            if (filled < N) filled++
            sinceHop++
            if (filled >= N && sinceHop >= HOP) {
                sinceHop = 0
                compute()
                sink(startFrame + i + 1, out)
            }
        }
    }

    private fun compute() {
        for (k in 0 until N) {
            re[k] = ring[(pos + k) % N] * win[k]
            im[k] = 0.0
        }
        fft()
        for (b in 0 until BANDS) {
            var e = 0.0
            for (k in lo[b]..hi[b]) e += re[k] * re[k] + im[k] * im[k]
            val msq = 2.0 * e / (N * winPow)                 // mean-square inside the band
            val db = 10.0 * log10(msq / 0.5 + 1e-12) + 2.0 * b // 0 dB = full-scale sine, +2 dB/band tilt
            out[b] = (((db + 80.0) / 70.0).coerceIn(0.0, 1.0) * 100.0).toInt()
        }
    }

    private fun fft() {
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while ((j and bit) != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= N) {
            val ang = -2.0 * PI / len
            val wlr = cos(ang)
            val wli = sin(ang)
            val half = len / 2
            var i = 0
            while (i < N) {
                var wr = 1.0
                var wi = 0.0
                for (k in 0 until half) {
                    val a = i + k
                    val b = a + half
                    val vr = re[b] * wr - im[b] * wi
                    val vi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - vr; im[b] = im[a] - vi
                    re[a] += vr; im[a] += vi
                    val nwr = wr * wlr - wi * wli
                    wi = wr * wli + wi * wlr
                    wr = nwr
                }
                i += len
            }
            len = len shl 1
        }
    }
}
