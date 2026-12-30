package com.example.stereoremote

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.net.Uri
import java.nio.ByteOrder

/** Common face for the two ways of playing a file. */
interface Engine {
    val isPlaying: Boolean
    val currentPosition: Int
    val duration: Int
    fun start()
    fun pause()
    fun seekTo(ms: Int)
    fun release()

    /** Latest 10-band spectrum (0..100 each), lined up with what is being heard. false = no analyzer in this engine. */
    fun bands(out: IntArray): Boolean = false
}

/** Normal Android playback (restoration off). */
class MpEngine(ctx: Context, uri: Uri, onDone: () -> Unit) : Engine {
    private val mp = MediaPlayer()

    init {
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            mp.setDataSource(ctx, uri)
            mp.setOnCompletionListener { onDone() }
            mp.setOnErrorListener { _, _, _ -> onDone(); true }
            mp.prepare()
        } catch (e: Exception) {
            mp.release()
            throw e
        }
    }

    override val isPlaying: Boolean get() = try { mp.isPlaying } catch (e: Exception) { false }
    override val currentPosition: Int get() = try { mp.currentPosition } catch (e: Exception) { 0 }
    override val duration: Int get() = try { mp.duration } catch (e: Exception) { 0 }
    override fun start() { mp.start() }
    override fun pause() { mp.pause() }
    override fun seekTo(ms: Int) { mp.seekTo(ms) }
    override fun release() { mp.release() }
}

/** Own decode pipeline: MediaCodec -> Restorer DSP -> AudioTrack. */
class DspEngine(ctx: Context, uri: Uri, private val level: Int, private val onDone: () -> Unit) : Engine {
    private val ex = MediaExtractor()
    private lateinit var codec: MediaCodec
    private lateinit var track: AudioTrack
    private lateinit var dsp: Restorer
    private lateinit var analyzer: SpectrumAnalyzer
    @Volatile private var written = 0L
    private val ringEnd = LongArray(256)
    private val ringVal = Array(256) { IntArray(SpectrumAnalyzer.BANDS) }
    private var ringCount = 0
    private val ringLock = Any()
    private var rate = 44100
    private var inCh = 2
    private var durMs = 0

    @Volatile private var playing = false
    @Volatile private var alive = true
    @Volatile private var seekReqUs = -1L
    @Volatile private var posBaseUs = 0L
    @Volatile private var headBase = 0

    private val worker = Thread { loop() }

    init {
        try {
            setup(ctx, uri)
        } catch (e: Exception) {
            cleanup()
            throw e
        }
        worker.start()
    }

    private fun setup(ctx: Context, uri: Uri) {
        ex.setDataSource(ctx, uri, null)
        var f: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val tf = ex.getTrackFormat(i)
            if ((tf.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                ex.selectTrack(i)
                f = tf
                break
            }
        }
        val fm = f ?: throw IllegalStateException("no audio track")
        val mime = fm.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("no mime")
        rate = fm.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        inCh = fm.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        durMs = if (fm.containsKey(MediaFormat.KEY_DURATION)) (fm.getLong(MediaFormat.KEY_DURATION) / 1000).toInt() else 0
        val br = if (fm.containsKey(MediaFormat.KEY_BIT_RATE)) fm.getInteger(MediaFormat.KEY_BIT_RATE) else 0
        dsp = Restorer(rate, level, cutoffForBitrate(br))
        analyzer = SpectrumAnalyzer(rate)

        codec = MediaCodec.createDecoderByType(mime)
        codec.configure(fm, null, null, 0)
        codec.start()

        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            )
            .setBufferSizeInBytes(maxOf(minBuf * 4, rate * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun pushRing(endFrame: Long, v: IntArray) {
        synchronized(ringLock) {
            val slot = ringCount % ringEnd.size
            ringEnd[slot] = endFrame
            System.arraycopy(v, 0, ringVal[slot], 0, v.size)
            ringCount++
        }
    }

    override fun bands(out: IntArray): Boolean {
        out.fill(0)
        if (!playing || !alive) return true
        val played = try { (track.playbackHeadPosition - headBase).toLong() } catch (e: Exception) { return false }
        synchronized(ringLock) {
            val oldest = maxOf(0, ringCount - ringEnd.size)
            var k = ringCount - 1
            while (k >= oldest) {
                val slot = k % ringEnd.size
                if (ringEnd[slot] - 2048 <= played) { // window centre has reached the speaker
                    System.arraycopy(ringVal[slot], 0, out, 0, out.size)
                    return true
                }
                k--
            }
        }
        return true
    }

    private fun cleanup() {
        try { if (this::codec.isInitialized) { codec.stop(); codec.release() } } catch (e: Exception) { }
        try { if (this::track.isInitialized) track.release() } catch (e: Exception) { }
        try { ex.release() } catch (e: Exception) { }
    }

    override val isPlaying: Boolean get() = playing && alive

    override val currentPosition: Int
        get() {
            val s = seekReqUs
            if (s >= 0) return (s / 1000).toInt()
            val played = try { (track.playbackHeadPosition - headBase).toLong() } catch (e: Exception) { 0L }
            val us = posBaseUs + maxOf(0L, played) * 1_000_000L / rate
            val ms = (us / 1000).toInt()
            return if (durMs > 0) minOf(ms, durMs) else ms
        }

    override val duration: Int get() = durMs

    override fun start() {
        playing = true
        try { track.play() } catch (e: Exception) { }
    }

    override fun pause() {
        playing = false
        try { track.pause() } catch (e: Exception) { }
    }

    override fun seekTo(ms: Int) { seekReqUs = ms * 1000L }

    override fun release() {
        alive = false
        playing = false
    }

    private fun loop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        val info = MediaCodec.BufferInfo()
        var inDone = false
        var outDone = false
        var natural = false
        var needBase = false
        var ch = inCh
        var isFloat = false
        var fbuf = FloatArray(8192)
        var sbuf = ShortArray(8192)
        try {
            while (alive && !outDone) {
                val s = seekReqUs
                if (s >= 0) {
                    seekReqUs = -1L
                    ex.seekTo(s, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush()
                    inDone = false
                    track.pause()
                    track.flush()
                    headBase = track.playbackHeadPosition
                    posBaseUs = s
                    written = 0L
                    synchronized(ringLock) { ringCount = 0 }
                    needBase = true
                    if (playing) track.play()
                }
                if (!playing) {
                    Thread.sleep(15)
                    continue
                }

                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(0)
                    if (ii >= 0) {
                        val ib = codec.getInputBuffer(ii)
                        val sz = if (ib != null) ex.readSampleData(ib, 0) else -1
                        if (sz < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }

                val oi = codec.dequeueOutputBuffer(info, 10_000L)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    isFloat = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                } else if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)
                    if (ob != null && info.size > 0 && ch > 0) {
                        if (needBase) {
                            posBaseUs = info.presentationTimeUs
                            needBase = false
                        }
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        ob.order(ByteOrder.nativeOrder())
                        val frames = (if (isFloat) info.size / 4 else info.size / 2) / ch
                        if (fbuf.size < frames * 2) {
                            fbuf = FloatArray(frames * 2)
                            sbuf = ShortArray(frames * 2)
                        }
                        if (isFloat) {
                            val fb = ob.asFloatBuffer()
                            for (i in 0 until frames) {
                                val l = fb.get(i * ch)
                                fbuf[2 * i] = l
                                fbuf[2 * i + 1] = if (ch > 1) fb.get(i * ch + 1) else l
                            }
                        } else {
                            val sb = ob.asShortBuffer()
                            for (i in 0 until frames) {
                                val l = sb.get(i * ch) / 32768f
                                fbuf[2 * i] = l
                                fbuf[2 * i + 1] = if (ch > 1) sb.get(i * ch + 1) / 32768f else l
                            }
                        }
                        dsp.process(fbuf, frames, sbuf)
                        analyzer.feed(sbuf, frames, written) { endFrame, v -> pushRing(endFrame, v) }

                        val total = frames * 2
                        var off = 0
                        while (off < total && alive && seekReqUs < 0) {
                            val n = track.write(sbuf, off, total - off, AudioTrack.WRITE_NON_BLOCKING)
                            if (n < 0) break
                            if (n == 0) Thread.sleep(5) else off += n
                        }
                        written += (off / 2).toLong()
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outDone = true
                        natural = true
                    }
                }
            }

            if (alive && natural) {
                // let what is still queued in the AudioTrack finish playing before moving on
                var waited = 0
                while (alive) {
                    val played = track.playbackHeadPosition - headBase
                    if (played >= written) break
                    Thread.sleep(20)
                    if (playing) waited += 20
                    if (waited >= 4000) break
                }
                if (alive) onDone()
            }
        } catch (e: Exception) {
            if (alive) onDone()
        } finally {
            alive = false
            playing = false
            cleanup()
        }
    }
}
