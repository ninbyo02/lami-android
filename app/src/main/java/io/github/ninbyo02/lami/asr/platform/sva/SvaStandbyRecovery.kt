package io.github.ninbyo02.lami.asr.platform.sva

import kotlin.math.abs

/** Keeps a noisy or failing DSP from repeatedly taking the microphone away from CPU standby. */
internal class SvaStandbyRecovery {
    private val rejectedWindows = ArrayDeque<Pair<Long, Long>>()
    private var retryAfterMillis = 0L

    fun canUseDsp(nowMillis: Long): Boolean = nowMillis >= retryAfterMillis

    val retryScheduled: Boolean get() = retryAfterMillis != 0L

    fun beginDspAttempt(nowMillis: Long): Boolean {
        if (!canUseDsp(nowMillis)) return false
        retryAfterMillis = 0L
        return true
    }

    fun shouldFallbackAfterRejection(captureStartedAt: Long, rearmedAt: Long): Boolean {
        rejectedWindows.addLast(captureStartedAt to rearmedAt)
        val cutoff = rearmedAt - OBSERVATION_MILLIS
        while (rejectedWindows.firstOrNull()?.second?.let { it <= cutoff } == true) {
            rejectedWindows.removeFirst()
        }
        // Short rejected captures can still leave frequent gaps in wake detection.
        // Limit both their frequency and the time spent recording and rearming.
        val activeMillis = rejectedWindows.sumOf { (start, end) -> end - maxOf(start, cutoff) }
        return rejectedWindows.size >= MAX_REJECTED_CANDIDATES || activeMillis >= MAX_ACTIVE_MILLIS
    }

    fun deferDsp(nowMillis: Long) {
        rejectedWindows.clear()
        retryAfterMillis = nowMillis + RECOVERY_MILLIS
    }

    fun reset() {
        rejectedWindows.clear()
        retryAfterMillis = 0L
    }

    private companion object {
        const val OBSERVATION_MILLIS = 60_000L
        const val MAX_REJECTED_CANDIDATES = 5
        const val MAX_ACTIVE_MILLIS = 45_000L
        const val RECOVERY_MILLIS = 120_000L
    }
}

/** Allow a recovery attempt only after enough quiet audio has reached the CPU keyword decoder. */
internal class SvaQuietRetry(private val canRetry: () -> Boolean) {
    private var quietSamples = 0

    fun accept(frame: FloatArray): Boolean {
        val quiet = frame.none { abs(it) > QUIET_PEAK } &&
            frame.sumOf { (it * it).toDouble() } <= frame.size * QUIET_MEAN_SQUARE
        if (!quiet) {
            quietSamples = 0
            return false
        }
        quietSamples += frame.size
        if (quietSamples < QUIET_SAMPLES) return false
        quietSamples = 0
        return canRetry()
    }

    private companion object {
        const val QUIET_PEAK = 0.02f
        const val QUIET_MEAN_SQUARE = 0.003 * 0.003
        const val QUIET_SAMPLES = 16_000 * 3 / 2
    }
}
