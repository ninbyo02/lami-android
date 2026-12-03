package io.github.ninbyo02.lami.infrared.atv

import kotlin.math.sqrt

data class AtvUtteranceConfig(
    val startThresholdRms: Double = 650.0,
    val continueThresholdRms: Double = 350.0,
    val minimumSpeechMillis: Int = 200,
    val endSilenceMillis: Int = 1_000,
    val noSpeechTimeoutMillis: Int = 10_000,
    val hardLimitMillis: Int = 30_000,
) {
    init {
        require(startThresholdRms.isFinite() && continueThresholdRms.isFinite())
        require(startThresholdRms > 0 && continueThresholdRms > 0 && continueThresholdRms <= startThresholdRms)
        require(minimumSpeechMillis in 20..2_000 && minimumSpeechMillis % 20 == 0)
        require(endSilenceMillis in 20..5_000 && endSilenceMillis % 20 == 0)
        require(noSpeechTimeoutMillis in minimumSpeechMillis..10_000 && noSpeechTimeoutMillis % 20 == 0)
        require(hardLimitMillis in noSpeechTimeoutMillis..30_000 && hardLimitMillis % 20 == 0)
    }
}

enum class AtvUtteranceEnd { END_SILENCE, NO_SPEECH, HARD_LIMIT }

data class AtvUtteranceDecision(
    val speechStarted: Boolean = false,
    val endReason: AtvUtteranceEnd? = null,
)

/**
 * Energy endpointing for one 8 kHz PCM16LE utterance. Inspired by LAMI ASR's EnergyVadEngine and
 * VadEndpointPolicy, adapted to 160-sample / 20 ms frames without a model or ASR dependency.
 *
 * This only decides when to stop. PCM is streamed live, including initial silence, so no onset
 * gate or additional pre-roll/replay is needed and quiet initial syllables are never clipped by
 * this policy. The only retained audio is one incomplete 320-byte analysis frame. TV audio can
 * also cross an energy threshold; this is not a speech recognizer or a voice-identity detector.
 */
class AtvUtteranceEndpoint(private val config: AtvUtteranceConfig = AtvUtteranceConfig()) : AutoCloseable {
    private val frame = ByteArray(FRAME_BYTES)
    private var used = 0
    private var frames = 0
    private var candidateFrames = 0
    private var silenceFrames = 0
    private var inSpeech = false
    private var closed = false
    private var terminal: AtvUtteranceEnd? = null

    var isSpeechConfirmed: Boolean = false
        private set
    val observedMillis: Int get() = frames * FRAME_MILLIS

    /** Partial frame and even half-sample boundaries are retained without changing input bytes. */
    fun accept(pcm: ByteArray, count: Int = pcm.size): AtvUtteranceDecision {
        check(!closed) { "The utterance endpoint is closed." }
        require(count in 0..pcm.size)
        terminal?.let { return AtvUtteranceDecision(endReason = it) }
        var offset = 0
        var started = false
        while (offset < count && terminal == null) {
            val size = minOf(frame.size - used, count - offset)
            pcm.copyInto(frame, used, offset, offset + size)
            used += size
            offset += size
            if (used == frame.size) {
                val before = isSpeechConfirmed
                consumeFrame()
                started = started || (!before && isSpeechConfirmed)
                frame.fill(0)
                used = 0
            }
        }
        return AtvUtteranceDecision(started, terminal)
    }

    override fun close() {
        frame.fill(0)
        used = 0
        closed = true
    }

    private fun consumeFrame() {
        var energy = 0.0
        for (index in frame.indices step 2) {
            val sample = ((frame[index].toInt() and 0xff) or (frame[index + 1].toInt() shl 8)).toShort().toDouble()
            energy += sample * sample
        }
        val rms = sqrt(energy / SAMPLES_PER_FRAME)
        inSpeech = rms >= if (inSpeech) config.continueThresholdRms else config.startThresholdRms
        frames++
        if (!isSpeechConfirmed) {
            candidateFrames = if (inSpeech) candidateFrames + 1 else 0
            if (candidateFrames * FRAME_MILLIS >= config.minimumSpeechMillis) isSpeechConfirmed = true
        }
        if (isSpeechConfirmed) {
            silenceFrames = if (inSpeech) 0 else silenceFrames + 1
            if (silenceFrames * FRAME_MILLIS >= config.endSilenceMillis) terminal = AtvUtteranceEnd.END_SILENCE
        } else if (observedMillis >= config.noSpeechTimeoutMillis) {
            terminal = AtvUtteranceEnd.NO_SPEECH
        }
        if (terminal == null && observedMillis >= config.hardLimitMillis) terminal = AtvUtteranceEnd.HARD_LIMIT
    }

    private companion object {
        const val SAMPLES_PER_FRAME = 160
        const val FRAME_BYTES = SAMPLES_PER_FRAME * 2
        const val FRAME_MILLIS = 20
    }
}
