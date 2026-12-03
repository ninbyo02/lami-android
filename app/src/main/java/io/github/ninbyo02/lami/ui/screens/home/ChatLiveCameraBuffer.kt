package io.github.ninbyo02.lami.ui.screens.home

/** A sampled JPEG and its capture time on the monotonic elapsed-realtime clock. */
internal data class ChatLiveCameraFrame(val jpeg: ByteArray, val elapsedRealtimeMs: Long)

internal class ChatLiveCameraBuffer {
    private val frames = ArrayDeque<ChatLiveCameraFrame>(MAX_FRAMES)
    private var lastSampleMs: Long? = null

    @Synchronized
    fun shouldSample(elapsedRealtimeMs: Long): Boolean = isSampleDue(elapsedRealtimeMs)

    @Synchronized
    fun offer(frame: ChatLiveCameraFrame): Boolean {
        if (frame.jpeg.isEmpty() || !isSampleDue(frame.elapsedRealtimeMs)) return false
        // The analyzer transfers ownership of the JPEG. Consumers treat it as read-only.
        lastSampleMs = frame.elapsedRealtimeMs
        removeExpiredFrames(frame.elapsedRealtimeMs)
        if (frames.size == MAX_FRAMES) frames.removeFirst()
        frames.addLast(frame)
        return true
    }

    @Synchronized
    fun snapshot(elapsedRealtimeMs: Long, maxFrames: Int = MAX_FRAMES): List<ChatLiveCameraFrame> {
        removeExpiredFrames(elapsedRealtimeMs)
        return frames.filter { it.elapsedRealtimeMs <= elapsedRealtimeMs }.takeLast(maxFrames.coerceAtLeast(0))
    }

    @Synchronized
    fun clear() {
        frames.clear()
        lastSampleMs = null
    }

    private fun isSampleDue(elapsedRealtimeMs: Long): Boolean {
        if (elapsedRealtimeMs < 0) return false
        return lastSampleMs?.let { elapsedRealtimeMs - it >= SAMPLE_INTERVAL_MS } ?: true
    }

    private fun removeExpiredFrames(elapsedRealtimeMs: Long) {
        while (frames.firstOrNull()?.let { elapsedRealtimeMs - it.elapsedRealtimeMs > WINDOW_MS } == true) {
            frames.removeFirst()
        }
    }

    companion object {
        const val MAX_FRAMES = 5
        private const val SAMPLE_INTERVAL_MS = 1_000L
        private const val WINDOW_MS = 5_000L
    }
}
