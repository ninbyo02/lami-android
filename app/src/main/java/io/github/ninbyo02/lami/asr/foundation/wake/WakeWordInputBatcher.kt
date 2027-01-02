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
    private val quietBatch = FloatArray(batch.size * QUIET_DECODE_STEPS)
    private var framesSinceDecode = 0
    private var observedDecode = false
    private var batching = false
    private var bufferingQuiet = false
    private var bufferedSamples = 0
    private var expectedDecodeSteps = 1

    init {
        require(framesPerDecode > 1)
    }

    val hasPendingAudio: Boolean get() = bufferedSamples != 0

    fun append(frame: FloatArray, quiet: Boolean = false): FloatArray? {
        require(frame.size == FRAME_SAMPLES)
        if (!batching) {
            framesSinceDecode++
            return frame
        }
        if (bufferedSamples == 0) bufferingQuiet = quiet
        val buffer = if (bufferingQuiet) quietBatch else batch
        frame.copyInto(buffer, destinationOffset = bufferedSamples)
        bufferedSamples += frame.size
        if (bufferedSamples % batch.size != 0) return null
        if (bufferingQuiet && quiet && bufferedSamples < buffer.size) return null
        expectedDecodeSteps = bufferedSamples / batch.size
        val input = if (bufferedSamples == buffer.size) buffer else {
            buffer.copyOf(bufferedSamples).also { buffer.fill(0f, toIndex = bufferedSamples) }
        }
        bufferedSamples = 0
        return input
    }

    fun bufferedSamplesAfterHit(decodeSteps: Int): Int =
        if (batching) (expectedDecodeSteps - decodeSteps).coerceAtLeast(0) * batch.size else 0

    /** The caller reports the number of native decode steps after each fed input. */
    fun onDecoded(count: Int) {
        if (batching) {
            if (count != expectedDecodeSteps) reset()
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
        quietBatch.fill(0f)
        framesSinceDecode = 0
        observedDecode = false
        batching = false
        bufferingQuiet = false
        bufferedSamples = 0
        expectedDecodeSteps = 1
    }

    override fun close() = reset()

    private companion object {
        const val FRAME_SAMPLES = 320
        const val QUIET_DECODE_STEPS = 4
    }
}
