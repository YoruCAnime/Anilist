package com.yoruc.multilive

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Writes an MP4 (H.264 + AAC). The picture comes from [inputSurface], which [VideoPipeline]
 * draws the bare video frames into; the sound comes from [AudioTap].
 */
class Recorder(private val file: File, val width: Int, val height: Int, bitrate: Int, private val tap: AudioTap) {

    val startNs: Long = System.nanoTime()
    val inputSurface: Surface

    private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val lock = Any()
    private var muxerStarted = false
    private var videoTrack = -1
    private var audioTrack = -1
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private var videoSamples = 0
    private var failed = false

    private class Sample(val video: Boolean, val data: ByteBuffer, val info: MediaCodec.BufferInfo)
    private val pending = ArrayList<Sample>()

    private val video: MediaCodec
    private val videoThread = HandlerThread("ml-venc").apply { start() }
    private val videoEos = CountDownLatch(1)

    private var audio: MediaCodec? = null
    private var audioThread: Thread? = null
    private val audioQueue = LinkedBlockingQueue<PcmChunk>()
    @Volatile private var stopping = false
    private val sampleRate = tap.sampleRate
    private val channels = tap.channels

    init {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        video = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        video.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                try {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        write(true, buf, info)
                    }
                    codec.releaseOutputBuffer(index, false)
                } catch (e: Throwable) {
                    e.printStackTrace()
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) videoEos.countDown()
            }
            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                e.printStackTrace()
                failed = true
                videoEos.countDown()
            }
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                synchronized(lock) { videoFormat = format; maybeStart() }
            }
        }, Handler(videoThread.looper))
        video.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = video.createInputSurface()
        video.start()

        if (tap.usable) {
            try {
                val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, if (channels == 1) 96_000 else 160_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                }
                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                codec.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                audio = codec
                audioThread = Thread({ audioLoop(codec) }, "ml-aenc").apply { start() }
                tap.attach { audioQueue.offer(it) }
            } catch (e: Throwable) {
                e.printStackTrace()
                audio = null
            }
        }
    }

    /** Finishes the file. Call off the main thread, after the pipeline stopped feeding frames. */
    fun stop(): Boolean {
        tap.detach()
        try { video.signalEndOfInputStream() } catch (e: Throwable) { e.printStackTrace() }
        videoEos.await(3, TimeUnit.SECONDS)
        stopping = true
        try { audioThread?.join(3000) } catch (_: InterruptedException) {}
        var ok = false
        synchronized(lock) {
            try {
                if (muxerStarted && videoSamples > 0 && !failed) { muxer.stop(); ok = true }
            } catch (e: Throwable) {
                e.printStackTrace()
            }
            try { muxer.release() } catch (_: Throwable) {}
            muxerStarted = false
            failed = true // nothing may be written from here on
        }
        try { video.stop() } catch (_: Throwable) {}
        try { video.release() } catch (_: Throwable) {}
        try { audio?.stop() } catch (_: Throwable) {}
        try { audio?.release() } catch (_: Throwable) {}
        inputSurface.release()
        videoThread.quitSafely()
        if (!ok) file.delete()
        return ok
    }

    private fun maybeStart() {
        if (muxerStarted || failed) return
        val vf = videoFormat ?: return
        if (audio != null && audioFormat == null) return
        try {
            videoTrack = muxer.addTrack(vf)
            audioFormat?.let { audioTrack = muxer.addTrack(it) }
            muxer.start()
            muxerStarted = true
            for (s in pending) writeNow(s.video, s.data, s.info)
            pending.clear()
        } catch (e: Throwable) {
            e.printStackTrace()
            failed = true
        }
    }

    private fun write(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo): Unit = synchronized(lock) {
        if (failed) return
        if (muxerStarted) {
            writeNow(isVideo, buf, info)
        } else {
            val copy = ByteBuffer.allocate(info.size)
            buf.position(info.offset).limit(info.offset + info.size)
            copy.put(buf).flip()
            val i = MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
            pending.add(Sample(isVideo, copy, i))
        }
    }

    private fun writeNow(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        val track = if (isVideo) videoTrack else audioTrack
        if (track < 0) return
        try {
            muxer.writeSampleData(track, buf, info)
            if (isVideo) videoSamples++
        } catch (e: Throwable) {
            e.printStackTrace()
        }
    }

    // ---- sound --------------------------------------------------------------------------

    private fun audioLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val frameBytes = channels * 2
        var lastPtsUs = -1L
        var fedAny = false
        val began = System.nanoTime()
        try {
            while (true) {
                val chunk = audioQueue.poll(20, TimeUnit.MILLISECONDS)
                if (chunk != null) {
                    val basePts = (chunk.playNs - startNs) / 1000
                    if (basePts >= 0) {
                        var off = 0
                        while (off < chunk.data.size) {
                            val idx = codec.dequeueInputBuffer(10_000)
                            if (idx < 0) { drainAudio(codec, info, false); continue }
                            val buf = codec.getInputBuffer(idx)!!
                            buf.clear()
                            val n = min(chunk.data.size - off, buf.capacity()) / frameBytes * frameBytes
                            if (n <= 0) { codec.queueInputBuffer(idx, 0, 0, max(0, lastPtsUs), 0); break }
                            buf.put(chunk.data, off, n)
                            var pts = basePts + (off / frameBytes) * 1_000_000L / sampleRate
                            if (pts <= lastPtsUs) pts = lastPtsUs + 1
                            lastPtsUs = pts
                            codec.queueInputBuffer(idx, 0, n, pts, 0)
                            fedAny = true
                            off += n
                        }
                    }
                } else if (!fedAny && System.nanoTime() - began > 700_000_000L) {
                    // A silent stream: give the encoder one empty frame so the file can start.
                    val idx = codec.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val buf = codec.getInputBuffer(idx)!!
                        buf.clear()
                        val n = min(1024 * frameBytes, buf.capacity())
                        buf.put(ByteArray(n))
                        lastPtsUs = (System.nanoTime() - startNs) / 1000
                        codec.queueInputBuffer(idx, 0, n, lastPtsUs, 0)
                        fedAny = true
                    }
                }
                drainAudio(codec, info, false)
                if (stopping && audioQueue.isEmpty()) break
            }
            val idx = codec.dequeueInputBuffer(200_000)
            if (idx >= 0) {
                codec.queueInputBuffer(idx, 0, 0, max(0, lastPtsUs + 1), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                drainAudio(codec, info, true)
            }
        } catch (e: Throwable) {
            e.printStackTrace()
        }
    }

    private fun drainAudio(codec: MediaCodec, info: MediaCodec.BufferInfo, toEnd: Boolean) {
        var tries = 0
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, if (toEnd) 20_000 else 0)
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                    synchronized(lock) { audioFormat = codec.outputFormat; maybeStart() }
                idx >= 0 -> {
                    val buf = codec.getOutputBuffer(idx)
                    if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        write(false, buf, info)
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                else -> if (!toEnd || ++tries > 50) return
            }
        }
    }
}
