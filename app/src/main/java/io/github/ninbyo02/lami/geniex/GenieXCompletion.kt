package io.github.ninbyo02.lami.geniex

import io.github.ninbyo02.lami.ui.model.InferenceStats
import io.github.ninbyo02.lami.ui.model.measuredDecodeRate
import java.util.Locale

// A ceiling, not a target length: EOS still ends short answers immediately.
internal const val GENIEX_CHAT_MAX_OUTPUT_TOKENS = 3072
internal const val GENIEX_DEFAULT_MAX_OUTPUT_TOKENS = 1536
internal const val GENIEX_STRUCTURED_MAX_OUTPUT_TOKENS = 256
internal const val GENIEX_CONTEXT_TOKENS = 4096

internal data class GenieXCompletion(
    val finishReason: String?,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val decodeDurationNs: Long? = null,
) {
    fun toInferenceStats() = InferenceStats(
        finishReason = finishReason,
        inputTokens = inputTokens.tokenCount(),
        outputTokens = outputTokens.tokenCount(),
        totalTokens = if (inputTokens != null && outputTokens != null) (inputTokens + outputTokens).tokenCount() else null,
        tokenCountMode = if (outputTokens != null) "exact" else null,
        tokensPerSecond = measuredDecodeRate(outputTokens.tokenCount(), decodeDurationNs),
        decodeDurationMs = decodeDurationNs?.div(1_000_000L),
        generationDurationNs = decodeDurationNs,
    )
}

internal data class GenieXReply(
    val text: String,
    val completion: GenieXCompletion? = null,
    val compute: ComputeTarget? = null,
)

internal fun genieXCompletion(
    rawReason: String?,
    inputTokens: Long?,
    outputTokens: Long?,
    maxTokens: Int,
    decodeTimeMs: Double? = null,
): GenieXCompletion {
    val reason = rawReason?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
    val normalized = when {
        reason in setOf("eos", "eos_token", "eog", "eog_token", "stop", "stop_word", "stop_sequence") -> "stop"
        reason in setOf("length", "max_tokens", "max_new_tokens", "token_limit", "limit", "n_predict") -> "length"
        reason in setOf("context_full", "context_limit", "context_length", "context_window", "n_ctx") -> "context_length"
        outputTokens != null && outputTokens >= maxTokens -> "length"
        else -> reason
    }
    val decodeDurationNs = decodeTimeMs?.times(1_000_000)?.takeIf { it > 0 && it < Long.MAX_VALUE.toDouble() }?.toLong()
    return GenieXCompletion(normalized, inputTokens?.takeIf { it >= 0 }, outputTokens?.takeIf { it >= 0 }, decodeDurationNs)
}

private fun Long?.tokenCount(): Int? = this?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
