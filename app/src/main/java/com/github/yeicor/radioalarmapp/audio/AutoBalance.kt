package com.github.yeicor.radioalarmapp.audio

import android.media.AudioFormat
import androidx.annotation.OptIn
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp

/**
 * Normalizes decoded audio towards a stable level. Loudness is measured from the audible
 * part of each buffer (silence is ignored) and limited by the buffer peak. The gain is
 * applied to the whole buffer: it drops instantly when the audio gets loud so transients
 * cannot overshoot, then releases smoothly over time when the audio gets quiet. Only gain
 * is applied, so pitch and intonation are untouched.
 *
 * PCM buffers handed to audio processors are always in native byte order, but
 * [ByteBuffer.duplicate] resets the buffer's order flag to big-endian. Every view created
 * here therefore restores [ByteOrder.nativeOrder] explicitly; otherwise the samples are
 * read byte-swapped and playback turns into white noise.
 */
@OptIn(UnstableApi::class)
class AutoBalanceProcessor(
    private val enabled: () -> Boolean,
    private val onGainChanged: (Float) -> Unit = {},
) : BaseAudioProcessor() {
    private companion object {
        /** Time constant for raising gain after a loud interval. */
        const val RELEASE_TIME_CONSTANT_SECONDS = 0.5
    }

    @Volatile
    var currentGain: Float = 1f
        private set

    private var encoding = AudioFormat.ENCODING_PCM_16BIT
    private var sampleRate = 44_100
    private var bytesPerFrame = 2
    private var smoothedGain = 1f

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != AudioFormat.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != AudioFormat.ENCODING_PCM_FLOAT &&
            inputAudioFormat.encoding != AudioFormat.ENCODING_PCM_8BIT
        ) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        encoding = inputAudioFormat.encoding
        sampleRate = inputAudioFormat.sampleRate.coerceAtLeast(1)
        val bytesPerSample = when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> 2
        }
        bytesPerFrame = inputAudioFormat.channelCount.coerceAtLeast(1) * bytesPerSample
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val active = enabled()
        val target = if (active) {
            val peak = AudioSignal.peak(inputBuffer, encoding)
            val level = AudioSignal.activeRms(inputBuffer, encoding, peak)
            // A silent buffer carries no information; hold the current gain instead of
            // drifting towards unity, so the next audible buffer starts at a stable level.
            if (level <= 0f) smoothedGain else AudioSignal.balanceGain(level, peak)
        } else {
            1f
        }
        when {
            !active -> smoothedGain = 1f
            // Instant attack: a loud buffer or transient must never wait for the release
            // curve, otherwise the old higher gain turns it into a clipping peak.
            target < smoothedGain -> smoothedGain = target
            target > smoothedGain -> {
                val frames = (size / bytesPerFrame).coerceAtLeast(1)
                val seconds = frames.toDouble() / sampleRate
                val release = 1.0 - exp(-seconds / RELEASE_TIME_CONSTANT_SECONDS)
                smoothedGain += (target - smoothedGain) * release.toFloat()
            }
        }
        currentGain = smoothedGain
        onGainChanged(smoothedGain)

        val output = replaceOutputBuffer(size).order(ByteOrder.nativeOrder())
        when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val samples = inputBuffer.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                val out = output.asFloatBuffer()
                while (samples.hasRemaining()) {
                    out.put((samples.get() * smoothedGain).coerceIn(-1f, 1f))
                }
            }

            AudioFormat.ENCODING_PCM_8BIT -> {
                while (inputBuffer.hasRemaining()) {
                    val value = (inputBuffer.get().toInt() and 0xFF) - 128
                    val scaled = (value * smoothedGain).toInt().coerceIn(-128, 127)
                    output.put((scaled + 128).toByte())
                }
            }

            else -> {
                val samples = inputBuffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
                val out = output.asShortBuffer()
                while (samples.hasRemaining()) {
                    out.put((samples.get() * smoothedGain).toInt().coerceIn(-32_768, 32_767).toShort())
                }
            }
        }
        inputBuffer.position(inputBuffer.limit())
        output.position(size)
        output.flip()
    }

    // Keep the gain across track/source changes so the new source starts at the level the
    // previous one ended with instead of jumping back to full volume.
    override fun onFlush() = Unit

    override fun onReset() {
        smoothedGain = 1f
        currentGain = 1f
        onGainChanged(1f)
    }
}
