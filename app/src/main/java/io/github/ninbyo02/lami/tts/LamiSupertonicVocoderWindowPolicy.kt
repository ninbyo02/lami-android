package io.github.ninbyo02.lami.tts

/**
 * The balanced NX733J comparison favored eight frames for its 18-code-point
 * greeting and sixteen for the 40/110-code-point inputs. Keep this conservative
 * split without changing the model's speed, voice, denoising, or sample rate.
 */
internal object LamiSupertonicVocoderWindowPolicy {
    const val SHORT_CHUNK_FRAMES = 8
    const val ADAPTIVE_TAIL_FRAMES = 32
    private const val LONG_CHUNK_FRAMES = 16
    private const val MAX_FRAMES = 256

    fun select(text: String, configuredFrames: Int?): Int =
        configuredFrames ?: if (text.codePointCount(0, text.length) >= 40) LONG_CHUNK_FRAMES else SHORT_CHUNK_FRAMES

    fun validate(chunkFrames: Int?, tailFrames: Int?) {
        require(chunkFrames == null || chunkFrames in 0..MAX_FRAMES) {
            "Supertonic vocoder chunk frames must be in 0..$MAX_FRAMES"
        }
        require(tailFrames == null || tailFrames in 0..MAX_FRAMES) {
            "Supertonic vocoder tail frames must be in 0..$MAX_FRAMES"
        }
        if (tailFrames == null || tailFrames == 0) return
        require(chunkFrames != 0) { "Supertonic vocoder tail frames require a nonzero chunk size" }
        // Automatic chunk sizing can choose either window depending on the utterance.
        val minimumTailFrames = chunkFrames ?: LONG_CHUNK_FRAMES
        require(tailFrames >= minimumTailFrames) {
            "Supertonic vocoder tail frames ($tailFrames) must be at least $minimumTailFrames for this chunk setting"
        }
    }
}
