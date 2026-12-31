package io.github.ninbyo02.lami.tts

internal const val QWEN_CODEC_EOS = 2150

internal class QwenCodecFrameBudget(
    val prefillSize: Int,
    capacity: Int,
    maxAudioFrames: Int = capacity,
) {
    val frameLimit = minOf(maxAudioFrames, capacity - prefillSize)
}

internal data class QwenCodecFrame(val lane: Int, val token: Int, val position: Int)

internal suspend fun generateQwenCodecFrames(
    budgets: List<QwenCodecFrameBudget>,
    checkActive: suspend () -> Unit,
    sampleToken: (lane: Int, frame: Int) -> Int,
    onEos: (lane: Int) -> Unit,
    onFrameLimit: () -> Nothing,
    generateBatch: suspend (List<QwenCodecFrame>) -> Unit,
) {
    val counts = IntArray(budgets.size)
    val completed = BooleanArray(budgets.size)
    val pending = ArrayList<QwenCodecFrame>(budgets.size)
    while (true) {
        pending.clear()
        for (lane in budgets.indices) {
            if (completed[lane]) continue
            checkActive()
            val frame = counts[lane]
            val token = sampleToken(lane, frame)
            if (token == QWEN_CODEC_EOS) {
                completed[lane] = true
                onEos(lane)
                continue
            }

            // The hidden state from the last valid position can still yield EOS.
            // Only an audio token would require another position in the cache.
            val budget = budgets[lane]
            if (frame >= budget.frameLimit) onFrameLimit()
            pending += QwenCodecFrame(lane, token, budget.prefillSize + frame)
            counts[lane]++
        }
        if (pending.isEmpty()) return
        generateBatch(pending)
    }
}
