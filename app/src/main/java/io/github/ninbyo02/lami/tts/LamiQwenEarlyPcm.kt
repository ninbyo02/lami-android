package io.github.ninbyo02.lami.tts

import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Experimental policy, explicitly enabled by the caller. Timing is evidence, not a stall guarantee. */
internal data class QwenEarlyPcmConfig(
    val sampleRate: Int = 24_000,
    val samplesPerFrame: Int = 1_920,
    val codeGroups: Int = 16,
    val maxStatefulFrames: Int = 128,
    val minimumSpeed: Double = 1.25,
    val reserveMillis: Long = 480,
    val rateIntervals: Int = 3,
    val minimumObservationMillis: Long = 240,
    val startupBudgetMillis: Long = 2_000,
) {
    init {
        require(sampleRate > 0 && samplesPerFrame > 0 && codeGroups > 0 && maxStatefulFrames > 0)
        require(minimumSpeed.isFinite() && minimumSpeed > 1.0)
        require(reserveMillis > 0 && rateIntervals >= 2 && minimumObservationMillis > 0)
        require(startupBudgetMillis >= minimumObservationMillis)
    }
}

/** Maintains independent rates for the codec producer and the waveform decoder. */
internal class QwenEarlyPcmGate(private val config: QwenEarlyPcmConfig, private val startNanos: Long) {
    private class Point(val samples: Long, val nanos: Long)
    private inner class Pace {
        private val points = ArrayDeque<Point>()
        fun observe(samples: Long, nanos: Long) {
            require(points.isEmpty() || (samples > points.last().samples && nanos >= points.last().nanos))
            points.addLast(Point(samples, nanos))
            // Keep enough wall time even when many batches complete faster than real time.
            val oldestNeeded = nanos - config.minimumObservationMillis * 1_000_000L
            while (points.size > config.rateIntervals + 1 && points.elementAt(1).nanos <= oldestNeeded) {
                points.removeFirst()
            }
        }
        fun ready(nowNanos: Long): Boolean {
            if (points.size < config.rateIntervals + 1) return false
            val first = points.first()
            val last = points.last()
            if (last.nanos - first.nanos < config.minimumObservationMillis * 1_000_000L) return false
            val window = points.toList()
            // A slow interval cannot be hidden by an earlier burst.
            for (index in 1 until window.size) {
                if (!fastEnough(window[index].samples - window[index - 1].samples,
                        window[index].nanos - window[index - 1].nanos)) return false
            }
            // Include time since the last completion so stale measurements cannot open the gate.
            return fastEnough(last.samples - first.samples, nowNanos - first.nanos)
        }
        private fun fastEnough(samples: Long, nanos: Long): Boolean =
            nanos >= 0 && samples.toDouble() * 1_000_000_000.0 >=
                nanos.toDouble() * config.sampleRate * config.minimumSpeed
    }
    private val producer = Pace()
    private val decoder = Pace()
    private var expired = false

    fun produced(totalFrames: Int, nanos: Long) {
        if (!expiredAt(nanos)) producer.observe(totalFrames.toLong() * config.samplesPerFrame, nanos)
    }

    fun decoded(totalSamples: Long, nanos: Long) {
        if (!expiredAt(nanos)) decoder.observe(totalSamples, nanos)
    }

    private fun expiredAt(nanos: Long): Boolean {
        if (nanos - startNanos > config.startupBudgetMillis * 1_000_000L) expired = true
        return expired
    }

    fun ready(bufferedSamples: Long, nowNanos: Long): Boolean {
        return !expiredAt(nowNanos) &&
            bufferedSamples * 1_000L >= config.reserveMillis * config.sampleRate &&
            producer.ready(nowNanos) && decoder.ready(nowNanos)
    }
}

internal data class QwenEarlyPcmReport(
    val startedBeforeEos: Boolean,
    val firstEmitMillis: Long?,
    val emittedSamples: Int,
    val fullDecoderOffsetSamples: Int?,
)

private sealed interface QwenPcmEvent {
    data class Produced(val totalFrames: Int, val nanos: Long) : QwenPcmEvent
    data class Pcm(val samples: FloatArray, val nanos: Long) : QwenPcmEvent
    data class Eos(val frames: Int, val codes: LongArray, val finishedNanos: Long) : QwenPcmEvent
    data class DecoderFailed(val failure: Throwable) : QwenPcmEvent
    data object DecoderDrained : QwenPcmEvent
}

/**
 * Consumes decoded PCM concurrently with codec generation. All delivery/gating state belongs to
 * this coroutine; only the waveform worker resets, appends to and finishes the stateful decoder.
 * A null decodeBatch selects full decoding for the segment. The full decoder runs after the
 * waveform worker has stopped. Sink failures and cancellation never trigger replay.
 */
internal suspend fun streamQwenEarlyPcm(
    config: QwenEarlyPcmConfig,
    checkActive: suspend () -> Unit,
    generate: suspend (suspend (LongArray) -> Unit) -> LongArray,
    resetDecoder: () -> Unit,
    decodeBatch: ((LongArray) -> FloatArray)?,
    decodeFull: suspend (LongArray) -> FloatArray,
    emit: suspend (FloatArray) -> Unit,
    finishDecoder: () -> Unit = {},
    readyAfterEos: (totalSamples: Int, bufferedSamples: Int) -> Boolean = { total, buffered -> buffered >= total },
    onDecoderFailure: (Throwable) -> Unit = {},
    onFullDecoderFallback: () -> Unit = {},
    onEarlyStart: () -> Unit = {},
    nowNanos: () -> Long = System::nanoTime,
    workerContext: CoroutineContext = Dispatchers.Default,
    // Prefetched batches retain the producer's original clock; queue draining is not throughput.
    generationStartedNanos: Long? = null,
    producedNanos: () -> Long = nowNanos,
    producerEosNanos: () -> Long? = { null },
): QwenEarlyPcmReport = coroutineScope {
    val startNanos = generationStartedNanos ?: nowNanos()
    suspend fun active() {
        currentCoroutineContext().ensureActive()
        checkActive()
    }
    val gate = QwenEarlyPcmGate(config, startNanos)
    val producerFinishedNanos = AtomicLong(Long.MAX_VALUE)
    val batches = Channel<LongArray>(2)
    // At most 128 frames of PCM are queued. Production events are tiny, one per codec batch.
    val events = Channel<QwenPcmEvent>(Channel.UNLIMITED)
    val finishStateful = CompletableDeferred<Boolean>()
    val waveform = if (decodeBatch == null) null else launch(workerContext) {
        try {
            var failure: Throwable? = null
            fun failed(cause: Throwable) {
                failure = cause
                events.trySend(QwenPcmEvent.DecoderFailed(cause)).getOrThrow()
            }
            try {
                resetDecoder()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cause: Exception) {
                failed(cause)
            } catch (cause: LinkageError) {
                failed(cause)
            }
            for (batch in batches) {
                active()
                if (failure != null) continue // Drain so generation can reach EOS for full fallback.
                try {
                    val samples = decodeBatch(batch)
                    require(samples.size == batch.size / config.codeGroups * config.samplesPerFrame)
                    events.send(QwenPcmEvent.Pcm(samples, nowNanos()))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (cause: Exception) {
                    failed(cause)
                } catch (cause: LinkageError) {
                    failed(cause)
                }
            }
            events.send(QwenPcmEvent.DecoderDrained)
            // The coordinator has the EOS, audibility and playback state needed to decide
            // whether the full decoder will replace this one.
            if (finishStateful.await()) {
                active()
                finishDecoder()
            }
        } catch (cancelled: CancellationException) {
            // A callback can throw cancellation without cancelling its Job. Wake the coordinator too.
            this@coroutineScope.cancel(cancelled)
            events.cancel(cancelled)
            throw cancelled
        }
    }
    val producer = async {
        var frames = 0
        try {
            val codes = generate { batch ->
                active()
                require(batch.isNotEmpty() && batch.size % config.codeGroups == 0)
                frames += batch.size / config.codeGroups
                events.send(QwenPcmEvent.Produced(frames, producedNanos()))
                if (waveform != null && frames <= config.maxStatefulFrames) batches.send(batch)
            }
            require(codes.size == frames * config.codeGroups)
            val finishedNanos = producerEosNanos() ?: nowNanos()
            producerFinishedNanos.set(finishedNanos)
            events.send(QwenPcmEvent.Eos(frames, codes, finishedNanos))
        } catch (cancelled: CancellationException) {
            this@coroutineScope.cancel(cancelled)
            events.cancel(cancelled)
            throw cancelled
        } finally {
            batches.close()
        }
    }
    val buffered = mutableListOf<FloatArray>()
    var bufferedSamples = 0
    var decodedSamples = 0L
    var hasAudiblePcm = false
    var eos: QwenPcmEvent.Eos? = null
    var decoderDrained = waveform == null
    var decoderFailure: Throwable? = null
    var overflow = false
    var started = false
    var emittedSamples = 0
    var firstEmitNanos: Long? = null

    suspend fun deliver(samples: FloatArray) {
        active()
        if (samples.isEmpty()) return
        val invokedNanos = nowNanos()
        val sourceFinishedNanos = producerEosNanos() ?: producerFinishedNanos.get()
        if (firstEmitNanos == null && invokedNanos < sourceFinishedNanos) onEarlyStart()
        emit(samples) // On sink failure, propagate; never retry a possibly delivered buffer.
        if (firstEmitNanos == null) firstEmitNanos = invokedNanos
        emittedSamples += samples.size
    }

    suspend fun maybeStart() {
        if (started || overflow || decoderFailure != null || !hasAudiblePcm) return
        val end = eos
        val ready = if (end != null) {
            readyAfterEos(end.frames * config.samplesPerFrame, bufferedSamples)
        } else gate.ready(bufferedSamples.toLong(), nowNanos())
        if (ready) {
            started = true
            for (part in buffered) deliver(part)
            buffered.clear()
            bufferedSamples = 0
        }
    }

    while (eos == null || !decoderDrained) {
        active()
        when (val event = events.receive()) {
            is QwenPcmEvent.Produced -> {
                gate.produced(event.totalFrames, event.nanos)
                if (event.totalFrames > config.maxStatefulFrames) {
                    overflow = true
                    buffered.clear()
                    bufferedSamples = 0
                }
            }
            is QwenPcmEvent.Pcm -> {
                decodedSamples += event.samples.size
                gate.decoded(decodedSamples, event.nanos)
                if (!overflow && decoderFailure == null) {
                    if (started) deliver(event.samples)
                    else {
                        buffered.add(event.samples)
                        bufferedSamples += event.samples.size
                        hasAudiblePcm = hasAudiblePcm || event.samples.any { abs(it) > 0.00001f }
                    }
                }
            }
            is QwenPcmEvent.Eos -> eos = event
            is QwenPcmEvent.DecoderFailed -> {
                decoderFailure = event.failure
                onDecoderFailure(event.failure)
                if (started) throw event.failure
                buffered.clear()
                bufferedSamples = 0
            }
            QwenPcmEvent.DecoderDrained -> decoderDrained = true
        }
        maybeStart()
    }
    producer.await()
    val end = checkNotNull(eos)
    val useFullDecoder = overflow || decoderFailure != null || !started
    finishStateful.complete(!useFullDecoder)
    waveform?.join()
    var fullOffset: Int? = null
    if (useFullDecoder) {
        if (waveform != null && !overflow && decoderFailure == null && !hasAudiblePcm) {
            onDecoderFailure(IllegalStateException("The stateful waveform decoder returned silent PCM"))
        }
        active()
        onFullDecoderFallback()
        val full = decodeFull(end.codes)
        active()
        // Stateful and full decoders must use the same sample timeline. Preserve already delivered
        // samples and emit only the suffix, including the first frame beyond the stateful limit.
        check(full.size >= emittedSamples) { "Full waveform is shorter than the emitted prefix" }
        fullOffset = emittedSamples
        deliver(if (emittedSamples == 0) full else full.copyOfRange(emittedSamples, full.size))
    }
    events.close()
    QwenEarlyPcmReport(
        firstEmitNanos?.let { it < end.finishedNanos } ?: false,
        firstEmitNanos?.let { (it - startNanos) / 1_000_000L },
        emittedSamples,
        fullOffset,
    )
}

internal const val QWEN_STREAMING_EARLY_SENTENCE_LIMIT = 32
