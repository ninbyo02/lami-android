package io.github.ninbyo02.lami.asr.foundation.wake

import kotlin.math.abs

/** Pause keyword inference after sustained near-silence on the 16 kHz handset microphone. */
internal class WakeWordStandbySilence {
    enum class Action { FEED, SKIP, RESUME }

    private var quietSamples = 0

    fun accept(frame: FloatArray): Action {
        if (!isQuiet(frame)) {
            val wasSkipping = quietSamples >= QUIET_SAMPLES
            quietSamples = 0
            return if (wasSkipping) Action.RESUME else Action.FEED
        }
        quietSamples = (quietSamples + frame.size).coerceAtMost(QUIET_SAMPLES)
        return if (quietSamples >= QUIET_SAMPLES) Action.SKIP else Action.FEED
    }

    private fun isQuiet(frame: FloatArray): Boolean {
        var energy = 0f
        val maxEnergy = frame.size * MAX_QUIET_MEAN_SQUARE
        for (sample in frame) {
            if (abs(sample) > MAX_QUIET_PEAK) return false
            energy += sample * sample
            if (energy > maxEnergy) return false
        }
        return true
    }

    companion object {
        // Replay the onset from microphone history before feeding new frames.
        const val PREROLL_SAMPLES = 16_000 * 96 / 100
        private const val QUIET_SAMPLES = 16_000 * 2
        private const val MAX_QUIET_PEAK = 0.008f
        private const val MAX_QUIET_MEAN_SQUARE = 0.0015f * 0.0015f
    }
}
