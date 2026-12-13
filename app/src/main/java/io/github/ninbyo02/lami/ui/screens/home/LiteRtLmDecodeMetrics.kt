package io.github.ninbyo02.lami.ui.screens.home

import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import kotlin.math.roundToLong

@OptIn(ExperimentalApi::class)
internal fun enableLiteRtLmBenchmarkMetrics() {
    // The SDK reads this flag when it initializes an engine for normal inference.
    ExperimentalFlags.enableBenchmark = true
}

internal data class LiteRtLmDecodeMetrics(val outputTokens: Int, val tokensPerSecond: Double) {
    val durationNs: Long? get() = (outputTokens * 1_000_000_000.0 / tokensPerSecond)
        .takeIf { it >= 1 && it < Long.MAX_VALUE.toDouble() }?.roundToLong()
}

internal fun liteRtLmDecodeMetrics(outputTokens: Int?, tokensPerSecond: Double?): LiteRtLmDecodeMetrics? {
    if (outputTokens == null || outputTokens <= 0 || tokensPerSecond == null ||
        !tokensPerSecond.isFinite() || tokensPerSecond <= 0.0
    ) return null
    return LiteRtLmDecodeMetrics(outputTokens, tokensPerSecond)
}

@OptIn(ExperimentalApi::class)
internal fun Conversation.completedDecodeMetrics(): LiteRtLmDecodeMetrics? = runCatching {
    val benchmark = getBenchmarkInfo()
    liteRtLmDecodeMetrics(benchmark.lastDecodeTokenCount, benchmark.lastDecodeTokensPerSecond)
}.getOrNull()
