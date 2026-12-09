package com.github.yeicor.radioalarmapp.audio

import android.media.AudioFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Shared PCM loudness helper used by both the stream probe and the live player watchdog.
 * A source only counts as audible when decoded samples rise above [SILENCE_RMS]
 * (about -50 dBFS), so a stream that returns packets but is effectively silent is
 * treated as a failure instead of a success.
 */
object AudioSignal {
    const val SILENCE_RMS = 0.003f

    /** Reasonable loudness for alarm audio; quieter sources are boosted, louder ones cut. */
    const val BALANCE_TARGET_RMS = 0.08f

    /** Never boost more than this (about +12 dB), so quiet audio stays natural. */
    const val BALANCE_MAX_GAIN = 4f

    /** Never cut more than this (about -12 dB), so a loud source is not silenced. */
    const val BALANCE_MIN_GAIN = 0.25f

    /** Output samples never exceed this magnitude, so transients cannot spike near full scale. */
    const val BALANCE_PEAK_CEILING = 0.5f

    /** Samples quieter than this fraction of the chunk peak do not count as audible content. */
    const val BALANCE_GATE_FRACTION = 0.10f

    private const val MAX_SAMPLES = 16_384

    fun rms(buffer: ByteBuffer, encoding: Int): Float {
        // duplicate() resets the order flag to big-endian; PCM here is native-endian.
        val copy = buffer.duplicate().order(ByteOrder.nativeOrder())
        return when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val samples = copy.asFloatBuffer()
                var sum = 0.0
                var count = 0
                while (samples.hasRemaining() && count < MAX_SAMPLES) {
                    val value = samples.get().toDouble()
                    sum += value * value
                    count++
                }
                if (count == 0) 0f else sqrt(sum / count).toFloat()
            }

            AudioFormat.ENCODING_PCM_8BIT -> {
                var sum = 0.0
                var count = 0
                while (copy.hasRemaining() && count < MAX_SAMPLES) {
                    val value = (copy.get().toInt() and 0xFF) - 128
                    sum += value.toDouble() * value
                    count++
                }
                if (count == 0) 0f else (sqrt(sum / count) / 128.0).toFloat()
            }

            else -> {
                val samples = copy.asShortBuffer()
                var sum = 0.0
                var count = 0
                while (samples.hasRemaining() && count < MAX_SAMPLES) {
                    val value = samples.get().toDouble()
                    sum += value * value
                    count++
                }
                if (count == 0) 0f else (sqrt(sum / count) / 32_768.0).toFloat()
            }
        }
    }

    /**
     * RMS of only the audible samples in a buffer. Plain RMS is diluted by silence, so a
     * chunk that is mostly quiet but contains a burst would be measured as very quiet and
     * boosted excessively. Samples below [BALANCE_GATE_FRACTION] of the chunk peak are
     * ignored instead, keeping the measurement focused on what can actually be heard.
     */
    fun activeRms(buffer: ByteBuffer, encoding: Int, peak: Float): Float {
        if (peak <= 0.0001f) return 0f
        val gate = peak * BALANCE_GATE_FRACTION
        val copy = buffer.duplicate().order(ByteOrder.nativeOrder())
        return when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val samples = copy.asFloatBuffer()
                var sum = 0.0
                var active = 0
                // Scan the whole buffer: the gain is applied to all of it, so a burst after
                // the first few thousand samples must still be part of the measurement.
                while (samples.hasRemaining()) {
                    val value = samples.get()
                    if (abs(value) >= gate) {
                        sum += value.toDouble() * value
                        active++
                    }
                }
                if (active == 0) 0f else sqrt(sum / active).toFloat()
            }

            AudioFormat.ENCODING_PCM_8BIT -> {
                var sum = 0.0
                var active = 0
                while (copy.hasRemaining()) {
                    val value = ((copy.get().toInt() and 0xFF) - 128) / 128f
                    if (abs(value) >= gate) {
                        sum += value.toDouble() * value
                        active++
                    }
                }
                if (active == 0) 0f else sqrt(sum / active).toFloat()
            }

            else -> {
                val samples = copy.asShortBuffer()
                var sum = 0.0
                var active = 0
                while (samples.hasRemaining()) {
                    val value = samples.get() / 32_768f
                    if (abs(value) >= gate) {
                        sum += value.toDouble() * value
                        active++
                    }
                }
                if (active == 0) 0f else sqrt(sum / active).toFloat()
            }
        }
    }

    fun isAudible(rms: Float, threshold: Float = SILENCE_RMS): Boolean = rms >= threshold

    fun peak(buffer: ByteBuffer, encoding: Int): Float {
        val copy = buffer.duplicate().order(ByteOrder.nativeOrder())
        return when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val samples = copy.asFloatBuffer()
                var peak = 0f
                // Must cover every sample: this peak bounds the gain applied to the whole
                // buffer, so skipping later samples could let a transient overshoot.
                while (samples.hasRemaining()) {
                    peak = maxOf(peak, kotlin.math.abs(samples.get()))
                }
                peak
            }

            AudioFormat.ENCODING_PCM_8BIT -> {
                var peak = 0
                while (copy.hasRemaining()) {
                    val value = (copy.get().toInt() and 0xFF) - 128
                    peak = maxOf(peak, kotlin.math.abs(value))
                }
                peak / 128f
            }

            else -> {
                val samples = copy.asShortBuffer()
                var peak = 0
                while (samples.hasRemaining()) {
                    peak = maxOf(peak, kotlin.math.abs(samples.get().toInt()))
                }
                peak / 32_768f
            }
        }
    }

    /**
     * Gain that moves a source towards [BALANCE_TARGET_RMS]. Quiet audio is boosted only as
     * far as its peaks allow; loud audio is cut. The peak ceiling keeps isolated transients
     * from being pushed near full scale, and both directions are capped so the alarm is
     * never silenced.
     *
     * [level] should be an active (silence-gated) RMS such as [activeRms] for chunk-based
     * balancing, or a plain RMS when only a whole-file estimate is available.
     */
    fun balanceGain(level: Float, peak: Float = 0f): Float {
        if (level <= 0.0001f) return 1f
        val desired = BALANCE_TARGET_RMS / level
        // Apply the peak ceiling even when the source is being attenuated: loud, peaky
        // audio can still overshoot if only the RMS target is followed.
        val peakGain = if (peak > 0.0001f) BALANCE_PEAK_CEILING / peak else BALANCE_MAX_GAIN
        return minOf(desired, peakGain).coerceIn(BALANCE_MIN_GAIN, BALANCE_MAX_GAIN)
    }
}
