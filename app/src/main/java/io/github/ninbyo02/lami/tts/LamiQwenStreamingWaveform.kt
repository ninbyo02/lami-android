package io.github.ninbyo02.lami.tts

/** One waveform owner; reset is allowed only after the preceding owner has joined. */
internal interface LamiQwenStreamingWaveform : AutoCloseable {
    val precision: String
    val backend: String
    val hardwareEvidence: String? get() = null
    val firstBatchFrames: Int get() = 2
    fun reset()
    fun append(codes: LongArray): FloatArray
    fun finish() {}
}

/**
 * Adapts a fixed-eight decoder to the existing book-major stream. The producer emits a short
 * batch only after EOS. Its padded suffix stays inside the decoder and never enters playback.
 */
internal class LamiQwenFixedBatchWaveform(
    override val hardwareEvidence: String,
    private val resetDecoder: () -> Unit,
    private val decode: (codes: LongArray, finalChunk: Boolean) -> FloatArray,
    private val finishDecoder: () -> Unit,
    private val closeDecoder: () -> Unit,
) : LamiQwenStreamingWaveform {
    override val precision = "fp32"
    override val backend = "litert_gpu"
    override val firstBatchFrames = 8
    private var frames = 0
    private var ended = false
    private var failed = false
    private var closed = false

    override fun reset() {
        check(!closed)
        try {
            resetDecoder()
            frames = 0
            ended = false
            failed = false
        } catch (failure: Throwable) {
            failed = true
            throw failure
        }
    }

    override fun append(codes: LongArray): FloatArray {
        check(!closed && !ended && !failed) { "Waveform needs reset before append" }
        require(codes.isNotEmpty() && codes.size % 16 == 0)
        val count = codes.size / 16
        require(count in 1..8 && count <= 128 - frames)
        require(codes.all { it in 0L..2047L })
        val finalChunk = count < 8 || frames + count == 128
        return try {
            decode(codes, finalChunk).also { pcm ->
                require(pcm.size == count * 1920 && pcm.all { it.isFinite() && it in -1f..1f })
                frames += count
                ended = finalChunk
            }
        } catch (failure: Throwable) {
            failed = true
            throw failure
        }
    }

    override fun finish() {
        check(!closed && !failed)
        if (ended) return
        try {
            finishDecoder()
            ended = true
        } catch (failure: Throwable) {
            failed = true
            throw failure
        }
    }

    override fun close() {
        if (closed) return
        try { closeDecoder() } finally { closed = true }
    }
}
