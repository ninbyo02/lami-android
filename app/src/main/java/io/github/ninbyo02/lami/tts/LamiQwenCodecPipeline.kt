package io.github.ninbyo02.lami.tts

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class QwenCodecPipelineConfig(
    val codeGroups: Int = 16,
    val maxFrames: Int = 128,
    val batchFrames: Int = 8,
) {
    init {
        require(codeGroups in 1..16 && maxFrames in 1..128 && batchFrames in 1..8)
    }
}

/** One segment, with two queued codec batches and at most one blocked sender. */
internal class QwenCodecSegmentFeed internal constructor(private val config: QwenCodecPipelineConfig) {
    private data class Packet(val codes: LongArray, val producedNanos: Long)
    private val packets = Channel<Packet>(2)
    private val claimed = AtomicBoolean()
    @Volatile private var producedFrames = 0
    @Volatile var lastBatchProducedNanos = 0L
        private set
    @Volatile var completedNanos = 0L
        private set
    @Volatile var fullyConsumed = false
        private set

    internal suspend fun send(batch: LongArray, producedNanos: Long) {
        currentCoroutineContext().ensureActive()
        require(batch.isNotEmpty() && batch.size % config.codeGroups == 0)
        val count = batch.size / config.codeGroups
        require(count <= config.batchFrames && count <= config.maxFrames - producedFrames)
        producedFrames += count
        packets.send(Packet(batch.copyOf(), producedNanos))
    }

    internal fun complete(nowNanos: Long) {
        require(producedFrames > 0)
        completedNanos = nowNanos
        packets.close()
    }

    internal fun fail(failure: Throwable) { packets.close(failure) }
    internal fun cancel() { packets.cancel() }

    /** Reconstructs book-major codes without changing their order or the source completion clock. */
    suspend fun forward(emit: suspend (LongArray) -> Unit): LongArray {
        check(claimed.compareAndSet(false, true)) { "Codec segment already consumed" }
        val storage = LongArray(config.maxFrames * config.codeGroups)
        var frames = 0
        for (packet in packets) {
            currentCoroutineContext().ensureActive()
            val count = packet.codes.size / config.codeGroups
            check(count <= config.maxFrames - frames)
            for (group in 0 until config.codeGroups) {
                packet.codes.copyInto(storage, group * config.maxFrames + frames,
                    group * count, (group + 1) * count)
            }
            frames += count
            lastBatchProducedNanos = packet.producedNanos
            emit(packet.codes)
        }
        require(frames > 0 && frames == producedFrames)
        val result = LongArray(frames * config.codeGroups)
        for (group in 0 until config.codeGroups) {
            storage.copyInto(result, group * frames, group * config.maxFrames,
                group * config.maxFrames + frames)
        }
        fullyConsumed = true
        return result
    }
}

/**
 * One codec owner may prepare the following segment while the single waveform owner finishes
 * the preceding one. Only one following segment is queued; PCM buffering remains with the caller.
 * Both workers finish before returning, including on revision, cancellation or sink failure.
 */
internal suspend fun <T> streamQwenCodecPipeline(
    inputs: Flow<T>,
    generate: suspend (sequence: Long, input: T, emit: suspend (LongArray) -> Unit) -> Unit,
    consume: suspend (sequence: Long, input: T, feed: QwenCodecSegmentFeed) -> Unit,
    checkActive: suspend () -> Unit,
    config: QwenCodecPipelineConfig = QwenCodecPipelineConfig(),
    nowNanos: () -> Long = System::nanoTime,
    producerContext: CoroutineContext = Dispatchers.Default,
) = coroutineScope {
    data class Segment<T>(val sequence: Long, val input: T, val feed: QwenCodecSegmentFeed)
    val segments = Channel<Segment<T>>(1, onUndeliveredElement = { it.feed.cancel() })
    val producer = launch(producerContext) {
        var nextSequence = 0L
        try {
            inputs.collect { input ->
                currentCoroutineContext().ensureActive()
                checkActive()
                val segment = Segment(nextSequence++, input, QwenCodecSegmentFeed(config))
                try {
                    segments.send(segment)
                    generate(segment.sequence, input) { batch ->
                        currentCoroutineContext().ensureActive()
                        checkActive()
                        segment.feed.send(batch, nowNanos())
                    }
                    currentCoroutineContext().ensureActive()
                    checkActive()
                    segment.feed.complete(nowNanos())
                } catch (failure: Throwable) {
                    segment.feed.fail(failure)
                    throw failure
                }
            }
        } catch (cancelled: CancellationException) {
            this@coroutineScope.cancel(cancelled)
            throw cancelled
        } finally {
            segments.close()
        }
    }
    try {
        for (segment in segments) {
            currentCoroutineContext().ensureActive()
            checkActive()
            try {
                consume(segment.sequence, segment.input, segment.feed)
                check(segment.feed.fullyConsumed) { "Waveform consumer did not drain codec segment" }
            } finally {
                segment.feed.cancel()
            }
        }
        producer.join()
    } finally {
        producer.cancel()
        segments.cancel()
        withContext(NonCancellable) { producer.join() }
    }
}
