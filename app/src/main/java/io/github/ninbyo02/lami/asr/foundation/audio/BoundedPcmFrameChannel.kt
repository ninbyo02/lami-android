package io.github.ninbyo02.lami.asr.foundation.audio

import java.util.concurrent.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Why a capture stream stopped without including raw audio or platform error payloads. */
enum class AudioCaptureFailure {
    BUFFER_OVERFLOW,
    PERMISSION_REVOKED,
    ROUTE_CHANGED,
    START_FAILED,
    READ_FAILED,
    NOT_INITIALIZED,
    WORKER_TERMINATION_FAILED,
}

class AudioCaptureException(
    val failure: AudioCaptureFailure,
) : IllegalStateException("audio capture failed: ${failure.name}")

internal class AudioCaptureCancellationException :
    CancellationException("audio capture cancelled")

enum class FrameOfferResult {
    ACCEPTED,
    OVERFLOW,
    CLOSED,
}

/**
 * Memory-only bounded PCM16 handoff backed by preallocated slots. The capture worker can use
 * [offerPcm16] without allocating a frame object. Terminal and consumed slots are zeroized.
 */
class BoundedPcmFrameChannel(
    private val capacityFrames: Int = DEFAULT_CAPACITY_FRAMES,
) : AutoCloseable {
    private val monitor = Any()
    private val slots: Array<ShortArray>
    private var readable: CompletableDeferred<Unit>? = null
    private var head = 0
    private var size = 0
    private var closed = false
    private var cancelled = false
    private var finished = false
    private var terminalFailure: AudioCaptureFailure? = null

    internal val failure: AudioCaptureFailure?
        get() = synchronized(monitor) { terminalFailure }

    init {
        require(capacityFrames > 0) { "capacityFrames must be positive" }
        slots = Array(capacityFrames) { ShortArray(FRAME_SAMPLES) }
    }

    /** Convenience boundary for non-capture callers. The capture worker uses [offerPcm16]. */
    fun offer(frame: Pcm16Frame): FrameOfferResult {
        require(frame.sampleRateHz == SAMPLE_RATE_HZ && frame.sampleCount == FRAME_SAMPLES) {
            "frame must be 16 kHz PCM16 with 320 samples"
        }
        val samples = frame.copySamples()
        return try {
            offerPcm16(samples)
        } finally {
            samples.fill(0)
        }
    }

    /** Copies one 20 ms frame into a preallocated slot; does not retain [samples]. */
    fun offerPcm16(samples: ShortArray): FrameOfferResult = updateAndWakeReaders {
        require(samples.size == FRAME_SAMPLES) { "PCM16 frame must contain 320 samples" }
        if (closed) return FrameOfferResult.CLOSED
        if (size == capacityFrames) {
            failLocked(AudioCaptureFailure.BUFFER_OVERFLOW)
            return@updateAndWakeReaders FrameOfferResult.OVERFLOW
        }
        val tail = (head + size) % capacityFrames
        samples.copyInto(slots[tail])
        size += 1
        FrameOfferResult.ACCEPTED
    }

    /** Frame allocation and defensive ownership copy occur on the consumer, not capture, thread. */
    suspend fun take(): Pcm16Frame? = takeValue<Pcm16Frame?>(null) { slot ->
        Pcm16Frame(SAMPLE_RATE_HZ, slot)
    }

    /** Keep lossless frame order without allocating a frame or a second PCM array in standby. */
    internal suspend fun takeFloatInto(target: FloatArray): Boolean {
        require(target.size == FRAME_SAMPLES)
        return takeValue(false) { slot ->
            for (index in slot.indices) target[index] = slot[index] / 32768f
            true
        }
    }

    private suspend inline fun <T> takeValue(eof: T, consume: (ShortArray) -> T): T {
        val context = currentCoroutineContext()
        while (true) {
            val signal = synchronized(monitor) {
                context.ensureActive()
                terminalFailure?.let { throw AudioCaptureException(it) }
                if (cancelled) throw AudioCaptureCancellationException()
                if (size > 0) {
                    val slot = slots[head]
                    val result = consume(slot)
                    slot.fill(0)
                    head = (head + 1) % capacityFrames
                    size -= 1
                    return result
                }
                if (closed) return eof
                readable ?: CompletableDeferred<Unit>().also { readable = it }
            }
            // The signal carries no PCM. A cancelled reader leaves the slots under channel ownership.
            signal.await()
        }
    }

    fun fail(failure: AudioCaptureFailure) {
        updateAndWakeReaders {
            if (closed) return
            failLocked(failure)
        }
    }

    fun cancel() {
        updateAndWakeReaders {
            if (closed && !finished) return
            clearSlotsLocked()
            finished = false
            cancelled = true
            closed = true
        }
    }

    /** Stop accepting input, but deliver already-captured full frames before EOF. */
    fun finish() {
        updateAndWakeReaders {
            if (closed) return
            finished = true
            closed = true
        }
    }

    override fun close() {
        updateAndWakeReaders {
            clearSlotsLocked()
            finished = false
            closed = true
        }
    }

    private inline fun <T> updateAndWakeReaders(update: () -> T): T {
        val waitingReaders: CompletableDeferred<Unit>?
        val result = synchronized(monitor) {
            val value = update()
            waitingReaders = readable
            readable = null
            value
        }
        waitingReaders?.complete(Unit)
        return result
    }

    private fun failLocked(failure: AudioCaptureFailure) {
        clearSlotsLocked()
        terminalFailure = failure
        closed = true
    }

    private fun clearSlotsLocked() {
        slots.forEach { it.fill(0) }
        head = 0
        size = 0
    }

    private companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val FRAME_SAMPLES = 320
        const val DEFAULT_CAPACITY_FRAMES = 25
    }
}
