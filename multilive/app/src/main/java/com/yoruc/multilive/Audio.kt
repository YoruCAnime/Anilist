package com.yoruc.multilive

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.nio.ByteBuffer
import java.util.ArrayDeque
import kotlin.math.max
import kotlin.math.min

/** One piece of the sound exactly as it is sent to the speaker, with the time it will be heard. */
class PcmChunk(val data: ByteArray, val playNs: Long)

/**
 * Receives the player's sound after the speed change, so a recording sounds like what you heard
 * (slow motion included). It also estimates when each piece will actually be heard, so sound and
 * picture stay together in the recording.
 */
class AudioTap : TeeAudioProcessor.AudioBufferSink {
    @Volatile var sampleRate = 0; private set
    @Volatile var channels = 0; private set
    @Volatile var encoding = C.ENCODING_INVALID; private set

    /** Length of the speaker buffer the player was built with. */
    @Volatile var bufferUs = 250_000L

    @Volatile var playing = false
        set(value) { synchronized(lock) { advance(System.nanoTime()); field = value } }

    private val lock = Any()
    private var queuedNs = 0L          // sound written but not yet heard
    private var lastNs = 0L
    private val recent = ArrayDeque<PcmChunk>()
    private var consumer: ((PcmChunk) -> Unit)? = null

    val usable: Boolean
        get() = sampleRate > 0 && channels in 1..2 && encoding == C.ENCODING_PCM_16BIT

    /** Starts delivering sound, beginning with what is still waiting in the speaker buffer. */
    fun attach(c: (PcmChunk) -> Unit) = synchronized(lock) {
        val now = System.nanoTime()
        for (chunk in recent) if (chunk.playNs >= now) c(chunk)
        consumer = c
    }

    fun detach() = synchronized(lock) { consumer = null }

    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) = synchronized(lock) {
        sampleRate = sampleRateHz
        channels = channelCount
        this.encoding = encoding
        queuedNs = 0
        lastNs = System.nanoTime()
        recent.clear()
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        val size = buffer.remaining()
        if (size <= 0 || !usable) return
        val data = ByteArray(size)
        buffer.get(data)
        synchronized(lock) {
            val now = System.nanoTime()
            advance(now)
            val chunk = PcmChunk(data, now + queuedNs + OUTPUT_LATENCY_NS)
            val durNs = size.toLong() * 1_000_000_000L / (sampleRate.toLong() * channels * 2)
            queuedNs = min(queuedNs + durNs, bufferUs * 1000L + durNs)
            recent.addLast(chunk)
            while (recent.isNotEmpty() && recent.first.playNs < now - 100_000_000L) recent.removeFirst()
            consumer?.invoke(chunk)
        }
    }

    private fun advance(now: Long) {
        if (playing) queuedNs = max(0L, queuedNs - (now - lastNs))
        lastNs = now
    }

    private companion object {
        const val OUTPUT_LATENCY_NS = 40_000_000L
    }
}

/** Speed change first, then the tap: the tap hears the same thing the speaker does. */
private class TapChain(tap: AudioTap) : AudioProcessorChain {
    private val sonic = SonicAudioProcessor()
    private val processors = arrayOf<AudioProcessor>(sonic, TeeAudioProcessor(tap))

    override fun getAudioProcessors(): Array<AudioProcessor> = processors

    override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters {
        sonic.setSpeed(playbackParameters.speed)
        sonic.setPitch(playbackParameters.pitch)
        return playbackParameters
    }

    override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean): Boolean = false

    override fun getMediaDuration(playoutDuration: Long): Long = sonic.getMediaDuration(playoutDuration)

    override fun getSkippedOutputFrameCount(): Long = 0
}

class TapRenderersFactory(context: Context, private val tap: AudioTap) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean
    ): AudioSink {
        return DefaultAudioSink.Builder(context)
            .setAudioProcessorChain(TapChain(tap))
            .setAudioTrackBufferSizeProvider { minBufferSizeInBytes, _, _, pcmFrameSize, sampleRate, _, _ ->
                val frame = max(1, pcmFrameSize)
                val want = (sampleRate.toLong() * frame * 250 / 1000).toInt()
                val size = max(minBufferSizeInBytes, want) / frame * frame
                if (sampleRate > 0) tap.bufferUs = size.toLong() / frame * 1_000_000L / sampleRate
                size
            }
            .build()
    }
}
