package io.github.ninbyo02.lami.asr.foundation.wake

import kotlin.math.abs

/** Pause keyword inference after sustained near-silence on the 16 kHz handset microphone. */
internal class WakeWordStandbySilence(private val decodeStrideSamples: Int) {
    sealed interface Action {
        data object Feed : Action
        data object Skip : Action
        data class Resume(val replaySamples: Int) : Action
    }

    private var quietSamples = 0
    private var quietEnergy = 0f
    private var replaySamples = 0

    fun accept(frame: FloatArray): Action {
        val meanSquareLimit = if (replaySamples == 0) MAX_QUIET_MEAN_SQUARE else {
            // In very quiet surroundings, even an onset below the absolute limit matters.
            (quietEnergy / quietSamples * 4).coerceIn(MIN_RESUME_MEAN_SQUARE, MAX_QUIET_MEAN_SQUARE)
        }
        val maxEnergy = frame.size * meanSquareLimit
        var frameEnergy = 0f
        for (sample in frame) {
            frameEnergy += sample * sample
            if (abs(sample) > MAX_QUIET_PEAK || frameEnergy > maxEnergy) {
                val action = if (replaySamples > 0) Action.Resume(replaySamples) else Action.Feed
                quietSamples = 0
                quietEnergy = 0f
                replaySamples = 0
                return action
            }
        }
        if (quietSamples < QUIET_SAMPLES) {
            quietSamples += frame.size
            quietEnergy += frameEnergy
            if (quietSamples < QUIET_SAMPLES) return Action.Feed
        }
        replaySamples += frame.size
        // Preserve the decoder's frame alignment and its state from before the pause.
        // Keep enough real audio to restore the context ahead of a weak first syllable.
        if (replaySamples >= PREROLL_SAMPLES + decodeStrideSamples) {
            replaySamples -= decodeStrideSamples
        }
        return Action.Skip
    }

    private companion object {
        const val PREROLL_SAMPLES = 16_000 * 512 / 100
        const val QUIET_SAMPLES = 16_000 * 64 / 10
        const val MAX_QUIET_PEAK = 0.008f
        const val MAX_QUIET_MEAN_SQUARE = 0.0015f * 0.0015f
        const val MIN_RESUME_MEAN_SQUARE = 0.0001f * 0.0001f
    }
}
