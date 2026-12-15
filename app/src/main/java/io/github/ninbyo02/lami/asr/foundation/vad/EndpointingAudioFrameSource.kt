package io.github.ninbyo02.lami.asr.foundation.vad

import io.github.ninbyo02.lami.asr.foundation.audio.AudioFrameSource
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Applies VAD and endpoint policy before frames reach ASR.
 *
 * One reader consumes the delegate. Endpoint decisions and retained PCM are serialized with stop.
 * A terminal finalize is exposed as end-of-stream. No-speech and explicit discard use
 * cancellation so the coordinator cannot publish an empty transcript.
 */
class EndpointingAudioFrameSource(
    private val delegate: AudioFrameSource,
    private val vad: VadEngine,
    private val policy: VadEndpointPolicy,
) : AudioFrameSource {
    private val monitor = Any()
    private val ready = ArrayDeque<Pcm16Frame>()
    private var terminal: VadEndpointTerminal? = null
    private var stopped = false
    private var closed = false

    override suspend fun read(): Pcm16Frame? {
        val context = currentCoroutineContext()
        while (true) {
            synchronized(monitor) {
                context.ensureActive()
                check(!closed) { "endpointing source is closed" }
                ready.pollFirst()?.let { return it }
                terminal?.let { return completeTerminal(it) }
            }
            val frame = delegate.read()
            synchronized(monitor) {
                context.ensureActive()
                terminal?.let { return completeTerminal(it) }
                val decision = if (frame == null) {
                    policy.stopAndFinalize()
                } else {
                    policy.onFrame(frame, vad.accept(frame))
                }
                check(frame != null || decision.terminal != null) {
                    "VAD policy did not terminate at end of input"
                }
                ready.addAll(decision.framesForAsr)
                terminal = decision.terminal
            }
        }
    }

    override fun stop() {
        synchronized(monitor) {
            if (stopped) return
            stopped = true
            if (terminal == null) {
                terminal = policy.cancelAndDiscard().terminal
            }
            while (ready.isNotEmpty()) ready.removeFirst().zeroizeUndelivered()
        }
        delegate.stop()
    }

    override fun close() {
        synchronized(monitor) {
            if (closed) return
            closed = true
        }
        var firstFailure: Throwable? = null
        try {
            stop()
        } catch (failure: Throwable) {
            firstFailure = failure
        }
        try {
            delegate.close()
        } catch (failure: Throwable) {
            if (firstFailure == null) firstFailure = failure
        }
        try {
            vad.close()
        } catch (failure: Throwable) {
            if (firstFailure == null) firstFailure = failure
        }
        firstFailure?.let { throw it }
    }

    private fun completeTerminal(value: VadEndpointTerminal): Pcm16Frame? = when (value) {
        is VadEndpointTerminal.Finalize -> null
        is VadEndpointTerminal.Discard -> throw VadInputDiscardedException(value.reason)
        is VadEndpointTerminal.Failed -> {
            throw IllegalStateException("VAD endpoint failed: ${value.reason.name}")
        }
    }
}

class VadInputDiscardedException(
    val reason: DiscardReason,
) : CancellationException("VAD input discarded: ${reason.name}")
