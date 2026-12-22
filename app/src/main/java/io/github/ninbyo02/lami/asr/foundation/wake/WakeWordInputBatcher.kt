package io.github.ninbyo02.lami.asr.foundation.wake

/**
 * Accumulates complete 20 ms frames between decoder boundaries. The first two
 * boundaries are observed using the normal frame-by-frame path. If the native
 * decoder subsequently disagrees with the expected stride, return to that path.
 *
 * Each returned buffer must be consumed synchronously before the next append.
 */
internal class WakeWordInputBatcher(
    private val framesPerDecode: Int,
) : AutoCloseable {
    private val batch = FloatArray(framesPerDecode * FRAME_SAMPLES)
    private var framesSinceDecode = 0
    private var observedDecode = false
    private var batching = false
    private var bufferedSamples = 0

    init {
        require(framesPerDecode > 1)
    }

    val hasPendingAudio: Boolean get() = bufferedSamples != 0

    fun append(frame: FloatArray): FloatArray? {
        require(frame.size == FRAME_SAMPLES)
        if (!batching) {
            framesSinceDecode++
            return frame
        }
        frame.copyInto(batch, destinationOffset = bufferedSamples)
        bufferedSamples += frame.size
        if (bufferedSamples < batch.size) return null
        bufferedSamples = 0
        return batch
    }

    /** The caller reports the number of native decode steps after each fed input. */
    fun onDecoded(count: Int) {
        if (batching) {
            if (count != 1) reset()
            return
        }
        if (count == 0) return
        if (count == 1 && observedDecode && framesSinceDecode == framesPerDecode) {
            batching = true
        }
        observedDecode = count == 1
        framesSinceDecode = 0
    }

    fun reset() {
        batch.fill(0f)
        framesSinceDecode = 0
        observedDecode = false
        batching = false
        bufferedSamples = 0
    }

    override fun close() = reset()

    private companion object {
        const val FRAME_SAMPLES = 320
    }
}
