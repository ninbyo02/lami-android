package io.github.ninbyo02.lami.asr.foundation.wake

import kotlin.math.abs

/** Identify when handset PCM can be fed to the keyword detector in larger batches. */
internal class WakeWordStandbySilence {
    private var quietSamples = 0
    private var quietEnergy = 0f

    fun isSustainedQuiet(frame: FloatArray): Boolean {
        val meanSquareLimit = if (quietSamples < QUIET_SAMPLES) MAX_QUIET_MEAN_SQUARE else {
            // Flush sooner when even a weak onset stands out from the room's noise floor.
            (quietEnergy / quietSamples * 4).coerceIn(MIN_RESUME_MEAN_SQUARE, MAX_QUIET_MEAN_SQUARE)
        }
        val maxEnergy = frame.size * meanSquareLimit
        var frameEnergy = 0f
        for (sample in frame) {
            frameEnergy += sample * sample
            if (abs(sample) > MAX_QUIET_PEAK || frameEnergy > maxEnergy) {
                quietSamples = 0
                quietEnergy = 0f
                return false
            }
        }
        if (quietSamples < QUIET_SAMPLES) {
            quietSamples += frame.size
            quietEnergy += frameEnergy
        }
        return quietSamples >= QUIET_SAMPLES
    }

    private companion object {
        const val QUIET_SAMPLES = 16_000 * 64 / 10
        const val MAX_QUIET_PEAK = 0.008f
        const val MAX_QUIET_MEAN_SQUARE = 0.0015f * 0.0015f
        const val MIN_RESUME_MEAN_SQUARE = 0.0001f * 0.0001f
    }
}
