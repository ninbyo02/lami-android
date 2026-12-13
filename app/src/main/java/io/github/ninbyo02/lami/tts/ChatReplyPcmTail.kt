package io.github.ninbyo02.lami.tts

import kotlin.math.abs

/** Hold only the excess quiet PCM that might be the end of the reply. */
internal class ChatReplyPcmTail(private val emit: suspend (FloatArray) -> Unit) {
    private val deferred = ArrayDeque<FloatArray>()
    private var deferredFrames = 0
    private var quietFramesSent = 0
    private var hasSignal = false

    suspend fun beginPhrase() {
        // Keep the preceding pause as soon as another spoken phrase is ready to synthesize.
        flush()
        quietFramesSent = 0
        hasSignal = false
    }

    suspend fun append(samples: FloatArray) {
        val quietStart = samples.indexOfLast { abs(it) >= QUIET_PEAK } + 1
        if (quietStart > 0) {
            flush()
            hasSignal = true
            quietFramesSent = 0
        }
        if (!hasSignal) {
            emit(samples)
            return
        }

        val keepQuiet = minOf(GUARD_FRAMES - quietFramesSent, samples.size - quietStart)
        val end = quietStart + keepQuiet
        quietFramesSent += keepQuiet
        if (end == samples.size) {
            emit(samples)
            return
        }
        if (end > 0) emit(samples.copyOfRange(0, end))
        val tail = samples.copyOfRange(end, samples.size)
        // Keep storage bounded if a model produces an unusually long low-level passage.
        if (tail.size > MAX_DEFERRED_FRAMES - deferredFrames) {
            flush()
            emit(tail)
        } else {
            deferred.addLast(tail)
            deferredFrames += tail.size
        }
    }

    fun finish() {
        deferred.clear()
        deferredFrames = 0
    }

    private suspend fun flush() {
        for (samples in deferred) emit(samples)
        finish()
    }

    private companion object {
        const val QUIET_PEAK = 0.0005f // About -66 dBFS, below the audible-onset threshold.
        const val GUARD_FRAMES = LamiPcmContract.SAMPLE_RATE / 10
        const val MAX_DEFERRED_FRAMES = LamiPcmContract.SAMPLE_RATE
    }
}
