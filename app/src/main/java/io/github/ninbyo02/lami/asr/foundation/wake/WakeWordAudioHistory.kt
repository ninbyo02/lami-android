package io.github.ninbyo02.lami.asr.foundation.wake

/** Keeps a bounded, in-memory microphone history for the streaming keyword detector. */
internal class WakeWordAudioHistory(capacitySamples: Int) : AutoCloseable {
    private val samples = FloatArray(capacitySamples)
    private var position = 0
    private var size = 0

    init {
        require(capacitySamples > 0)
    }

    fun append(pcm: FloatArray) {
        require(pcm.size <= samples.size)
        val first = minOf(pcm.size, samples.size - position)
        pcm.copyInto(samples, destinationOffset = position, endIndex = first)
        pcm.copyInto(samples, startIndex = first)
        position = (position + pcm.size) % samples.size
        size = minOf(samples.size, size + pcm.size)
    }

    fun recent(sampleCount: Int, leadingPaddingSamples: Int = 0): FloatArray {
        require(sampleCount >= 0)
        require(leadingPaddingSamples >= 0)
        val count = minOf(sampleCount, size)
        val start = (position - count + samples.size) % samples.size
        val first = minOf(count, samples.size - start)
        return FloatArray(count + leadingPaddingSamples).also { result ->
            samples.copyInto(result, destinationOffset = leadingPaddingSamples,
                startIndex = start, endIndex = start + first)
            samples.copyInto(result, destinationOffset = leadingPaddingSamples + first, endIndex = count - first)
        }
    }

    override fun close() {
        samples.fill(0f)
        position = 0
        size = 0
    }
}
