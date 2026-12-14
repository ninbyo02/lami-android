package io.github.ninbyo02.lami.ui.screens.home

internal data class LiveTurnPrediction(val probability: Float, val readyAtMs: Long)

internal data class LiveTurnPauseObservation(
    val resumed: Boolean,
    val legacyDelayMs: Long?,
    val predictionDelayMs: Long?,
    val probability: Float?,
    val extraWaitMs: Long = 0,
    val shortenedByMs: Long = 0,
) {
    val predictsEnd: Boolean get() = probability?.let { it > 0.5f } == true
}

/** The audio source and its pause callback use the same capture coroutine. */
internal class LiveTurnPcmTail(private val bytes: ByteArray = ByteArray(8 * 16_000 * 2)) {
    private var next = 0
    private var size = 0
    private var partialSample = 0

    init {
        require(bytes.size >= 2 && bytes.size % 2 == 0)
    }

    fun append(chunk: ByteArray, count: Int) {
        require(count in 0..chunk.size)
        val kept = minOf(count, bytes.size)
        val offset = count - kept
        val first = minOf(kept, bytes.size - next)
        chunk.copyInto(bytes, next, offset, offset + first)
        chunk.copyInto(bytes, 0, offset + first, count)
        next = (next + kept) % bytes.size
        size = minOf(size + kept, bytes.size)
        partialSample = (partialSample + count) % 2
    }

    fun snapshot(): ByteArray {
        val alignedSize = (size - partialSample).coerceAtLeast(0) and -2
        val start = (next - partialSample - alignedSize + 2 * bytes.size) % bytes.size
        val result = ByteArray(alignedSize)
        val first = minOf(alignedSize, bytes.size - start)
        bytes.copyInto(result, 0, start, start + first)
        bytes.copyInto(result, first, 0, alignedSize - first)
        return result
    }

    fun clear() {
        bytes.fill(0)
        next = 0
        size = 0
        partialSample = 0
    }
}

/** Each result belongs to the exact pause that supplied its audio. Called on Main. */
internal class LiveTurnComparisonCapture(
    private val request: (ByteArray, (LiveTurnPrediction) -> Unit) -> Unit,
    private val report: (LiveTurnPauseObservation) -> Unit,
) {
    val audio = LiveTurnPcmTail()
    private class Pause(val startedAtMs: Long) {
        var prediction: LiveTurnPrediction? = null
        var extraWaitStartedAtMs: Long? = null
    }
    private var pending: Pause? = null

    fun paused(nowMs: Long, pcm: ByteArray, onPredictionReady: () -> Unit = {}) {
        if (pcm.isEmpty()) return
        val pause = Pause(nowMs)
        pending = pause
        request(pcm) { prediction ->
            if (pending === pause) {
                pause.prediction = prediction
                onPredictionReady()
            }
        }
    }

    fun resumed(nowMs: Long) = finish(nowMs, resumed = true)

    fun legacyEnded(nowMs: Long, plannedEndAtMs: Long? = null) =
        finish(nowMs, resumed = false, plannedEndAtMs = plannedEndAtMs)

    fun predictionForPause(startedAtMs: Long?): LiveTurnPrediction? =
        pending?.takeIf { it.startedAtMs == startedAtMs }?.prediction

    fun beginExtraWait(nowMs: Long) {
        pending?.let { if (it.extraWaitStartedAtMs == null) it.extraWaitStartedAtMs = nowMs }
    }

    fun discardPause() {
        pending = null
    }

    private fun finish(nowMs: Long, resumed: Boolean, plannedEndAtMs: Long? = null) {
        val pause = pending ?: return
        pending = null
        val prediction = pause.prediction?.takeIf { it.readyAtMs in pause.startedAtMs..nowMs }
        val legacyEndedAt = pause.extraWaitStartedAtMs ?: plannedEndAtMs ?: nowMs
        report(LiveTurnPauseObservation(
            resumed = resumed,
            legacyDelayMs = if (resumed) null else (legacyEndedAt - pause.startedAtMs).coerceAtLeast(0),
            predictionDelayMs = prediction?.let { it.readyAtMs - pause.startedAtMs },
            probability = prediction?.probability,
            extraWaitMs = (nowMs - legacyEndedAt).coerceAtLeast(0),
            shortenedByMs = (legacyEndedAt - nowMs).coerceAtLeast(0),
        ))
    }
}

internal data class LiveTurnComparisonSnapshot(
    val pauses: Int = 0,
    val classified: Int = 0,
    val continuations: Int = 0,
    val earlyCandidates: Int = 0,
    val lastEndpoint: LiveTurnPauseObservation? = null,
    val unavailable: Boolean = false,
    val extendedPauses: Int = 0,
    val resumedAfterExtension: Int = 0,
    val shortenedPauses: Int = 0,
) {
    fun record(pause: LiveTurnPauseObservation) = copy(
        pauses = pauses + 1,
        classified = classified + if (pause.predictionDelayMs != null) 1 else 0,
        continuations = continuations + if (pause.resumed) 1 else 0,
        earlyCandidates = earlyCandidates + if (pause.resumed && pause.predictsEnd) 1 else 0,
        lastEndpoint = if (pause.resumed) lastEndpoint else pause,
        extendedPauses = extendedPauses + if (pause.extraWaitMs > 0) 1 else 0,
        resumedAfterExtension = resumedAfterExtension + if (pause.resumed && pause.extraWaitMs > 0) 1 else 0,
        shortenedPauses = shortenedPauses + if (pause.shortenedByMs > 0) 1 else 0,
    )
}
