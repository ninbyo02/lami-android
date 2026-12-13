package io.github.ninbyo02.lami.ui.model

internal fun measuredDecodeRate(outputTokens: Int?, durationNs: Long?, reportedRate: Double? = null): Double? =
    reportedRate?.takeIf { it.isFinite() && it >= 0.0 }
        ?: if (outputTokens != null && outputTokens >= 0 && durationNs != null && durationNs > 0L) {
            outputTokens * 1_000_000_000.0 / durationNs
        } else null

/** Monotonic time and backend-reported decode rate for a single inference request. */
internal class LiveInferenceProgress(private val startedAtMs: Long) {
    @Volatile private var completedAtMs: Long? = null
    @Volatile var backendTokensPerSecond: Double? = null

    val isComplete: Boolean get() = completedAtMs != null

    fun elapsedMs(nowMs: Long): Long = ((completedAtMs ?: nowMs) - startedAtMs).coerceAtLeast(0L)

    fun complete(nowMs: Long) {
        if (completedAtMs == null) completedAtMs = nowMs
    }
}

/** Samples visible text independently of transport chunks and backend token counts. */
internal class InferenceDisplayRate {
    private var firstVisibleAtMs: Long? = null
    private var firstCharacterCount = 0
    private var currentCharacterCount = 0
    private var lastText: String? = null

    fun sample(text: String?, nowMs: Long): Double? {
        if (text != lastText) {
            lastText = text
            currentCharacterCount = text?.codePointCount(0, text.length) ?: 0
            if (firstVisibleAtMs == null && !text.isNullOrBlank()) {
                firstVisibleAtMs = nowMs
                firstCharacterCount = currentCharacterCount
            }
        }
        val first = firstVisibleAtMs ?: return null
        val additionalCharacters = currentCharacterCount - firstCharacterCount
        val elapsedMs = nowMs - first
        return if (elapsedMs > 0L && additionalCharacters > 0) additionalCharacters * 1000.0 / elapsedMs else null
    }
}
