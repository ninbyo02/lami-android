package io.github.ninbyo02.lami.asr.foundation.vad

import io.github.ninbyo02.lami.asr.foundation.audio.AudioFrameSource
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Applies VAD and endpoint policy before frames reach ASR.
 *
 * A single owner serializes reading, stopping, and closing. Cancelling the read coroutine wakes
 * its frame wait so that the owner can discard the endpoint state and retained PCM.
 * A terminal finalize is exposed as end-of-stream. No-speech and explicit discard use
 * cancellation so the coordinator cannot publish an empty transcript.
 */
class EndpointingAudioFrameSource(
    private val delegate: AudioFrameSource,
    private val vad: VadEngine,
    private val policy: VadEndpointPolicy,
    private val checkOwnerCancellation: () -> Unit = {},
) : AudioFrameSource {
    private val closeMonitor = Any()
    private val ready = ArrayDeque<Pcm16Frame>()
    private var terminal: VadEndpointTerminal? = null
    private var stopped = false
    private var closed = false
    private var delegateClosed = false
    private var vadClosed = false

    override suspend fun read(): Pcm16Frame? {
        val context = currentCoroutineContext()
        while (true) {
            ensureReading(context)
            check(!closed) { "endpointing source is closed" }
            ready.pollFirst()?.let { return it }
            terminal?.let { return completeTerminal(it) }

            val frame = delegate.read()
            ensureReading(context, frame)
            val decision = if (frame == null) {
                policy.stopAndFinalize()
            } else {
                val event = vad.accept(frame)
                ensureReading(context, frame)
                policy.onFrame(frame, event)
            }
            check(frame != null || decision.terminal != null) {
                "VAD policy did not terminate at end of input"
            }
            ready.addAll(decision.framesForAsr)
            terminal = decision.terminal
        }
    }

    private fun ensureReading(context: CoroutineContext, frame: Pcm16Frame? = null) {
        try {
            context.ensureActive()
            checkOwnerCancellation()
        } catch (cancelled: CancellationException) {
            frame?.zeroizeUndelivered()
            throw cancelled
        }
    }

    override fun stop() {
        if (stopped) return
        stopped = true
        if (terminal == null) {
            terminal = policy.cancelAndDiscard().terminal
        }
        while (ready.isNotEmpty()) ready.removeFirst().zeroizeUndelivered()
        delegate.stop()
    }

    override fun close() {
        synchronized(closeMonitor) {
            closed = true
            val stopFailure = runCatching { stop() }.exceptionOrNull()
            val delegateFailure = runCatching {
                if (!delegateClosed) {
                    delegate.close()
                    delegateClosed = true
                }
            }.exceptionOrNull()
            val vadFailure = runCatching {
                if (!vadClosed) {
                    vad.close()
                    vadClosed = true
                }
            }.exceptionOrNull()
            (stopFailure ?: delegateFailure ?: vadFailure)?.let { throw it }
        }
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
