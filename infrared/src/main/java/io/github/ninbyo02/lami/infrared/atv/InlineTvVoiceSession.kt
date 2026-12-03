package io.github.ninbyo02.lami.infrared.atv

import java.io.IOException

enum class InlineTvVoicePhase { IDLE, CONNECTING, PREPARING, LISTENING, PROCESSING, STOPPING }
enum class InlineTvVoiceOutcome { NONE, COMPLETED, CANCELLED, FAILED }

data class InlineTvVoiceState(
    val phase: InlineTvVoicePhase,
    val deviceId: String? = null,
    val outcome: InlineTvVoiceOutcome = InlineTvVoiceOutcome.NONE,
    val failure: Throwable? = null,
)

internal data class InlineTvVoiceCallbacks(
    val preparing: () -> Unit,
    val listening: () -> Unit,
    val processing: () -> Unit,
    val failed: (Throwable) -> Unit,
    val stopped: () -> Unit,
)

/**
 * Binds one explicitly requested utterance to its device without opening another screen.
 * Entry methods and dispatched callbacks belong to one serialized owner (normally the UI thread).
 * [dispatch] must preserve callback order. [isTargetValid] must also be safe on the capture worker:
 * it is checked again immediately before constructing a transport or a microphone source.
 *
 * Cancellation stops the existing controller immediately, discards its pending audio, and leaves
 * the cancel state busy until cleanup's stopped callback is delivered. Delayed callbacks cannot
 * reactivate the microphone button, cue, or another device. Permission and ready-cue UI belong to
 * the caller; this adapter never requests permission, saves settings, retries, or starts itself.
 */
class InlineTvVoiceSession internal constructor(
    private val isTargetValid: (String) -> Boolean,
    private val dispatch: (() -> Unit) -> Unit,
    private val onState: (InlineTvVoiceState) -> Unit,
    private val onReleased: () -> Unit = {},
    private val controllerFactory: (String, InlineTvVoiceCallbacks) -> AtvVoiceController,
) : AutoCloseable {
    constructor(
        transportFactory: (String) -> AtvVoiceTransport,
        sourceFactory: () -> AtvVoiceSource = { AndroidMicrophoneSource() },
        isTargetValid: (String) -> Boolean,
        dispatch: (() -> Unit) -> Unit,
        onState: (InlineTvVoiceState) -> Unit,
        onReleased: () -> Unit = {},
    ) : this(isTargetValid, dispatch, onState, onReleased, { id, callbacks ->
        AtvVoiceController(
            transportFactory = {
                if (!isTargetValid(id)) throw IOException("対象が変わったため、TVの音声入力を中止しました。")
                transportFactory(id)
            },
            sourceFactory = {
                if (!isTargetValid(id)) throw IOException("対象が変わったため、TVの音声入力を中止しました。")
                sourceFactory()
            },
            onStartingVoice = callbacks.preparing,
            onListening = callbacks.listening,
            onProcessing = callbacks.processing,
            onFailure = callbacks.failed,
            onStopped = callbacks.stopped,
        )
    })

    @Volatile private var current: Active? = null
    @Volatile private var closed = false
    @Volatile var state = InlineTvVoiceState(InlineTvVoicePhase.IDLE)
        private set
    val isBusy: Boolean get() = current != null
    val deviceId: String? get() = current?.id

    fun start(deviceId: String): Boolean {
        if (closed || current != null || deviceId.isBlank() || !valid(deviceId)) return false
        val active = Active(deviceId)
        val callbacks = InlineTvVoiceCallbacks(
            preparing = preparing@{
                if (current !== active || active.cancelled || closed) return@preparing
                // connect() may finish after the selected device or its paired endpoint changed.
                // Reject on the worker before core.beginVoice() can send SEARCH; waiting for the
                // queued UI stage callback would leave a window for an old-target activation.
                if (!valid(active.id)) throw IOException("対象が変わったため、TVの音声入力を中止しました。")
                dispatch { stage(active, InlineTvVoicePhase.PREPARING) }
            },
            listening = { dispatch { stage(active, InlineTvVoicePhase.LISTENING) } },
            processing = { dispatch { stage(active, InlineTvVoicePhase.PROCESSING) } },
            failed = { error -> dispatch {
                if (current === active && !active.cancelled && !closed && valid(active.id)) active.failure = error
            } },
            stopped = { dispatch { complete(active) } },
        )
        try {
            active.controller = controllerFactory(deviceId, callbacks)
        } catch (error: Exception) {
            publish(InlineTvVoiceState(InlineTvVoicePhase.IDLE, deviceId,
                InlineTvVoiceOutcome.FAILED, error))
            return false
        }
        current = active
        publish(InlineTvVoiceState(InlineTvVoicePhase.CONNECTING, deviceId))
        // The state listener may itself switch targets or cancel while updating its screen.
        if (current !== active || active.cancelled || closed) return false
        if (!valid(deviceId)) { cancel(); return false }
        active.started = true
        val accepted = active.controller.start()
        if (!accepted && current === active) {
            active.failure = IOException("TVの音声入力を開始できませんでした。もう一度お試しください。")
            complete(active)
        }
        return accepted
    }

    fun cancel() {
        val active = current ?: return
        if (active.cancelled) return
        active.cancelled = true
        active.failure = null
        publish(InlineTvVoiceState(InlineTvVoicePhase.STOPPING, active.id))
        active.controller.stop(finishUtterance = false)
        if (!active.started) complete(active)
    }

    /** Stop capture normally (for example, a wall-clock capture limit), preserving its tail. */
    fun finish() {
        val active = current ?: return
        if (closed || active.cancelled) return
        if (active.controller.isListening || active.controller.isProcessing) {
            active.controller.stop(finishUtterance = true)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        // Stop resources before detaching; the accepted worker still delivers cleanup once.
        cancel()
        current?.controller?.close()
    }

    private fun stage(active: Active, phase: InlineTvVoicePhase) {
        if (current !== active || closed || active.cancelled) return
        if (!valid(active.id)) { cancel(); return }
        val controller = active.controller
        val stillCurrent = when (phase) {
            InlineTvVoicePhase.PREPARING -> controller.isBusy && !controller.isListening && !controller.isProcessing
            InlineTvVoicePhase.LISTENING -> controller.isListening
            InlineTvVoicePhase.PROCESSING -> controller.isProcessing
            else -> false
        }
        if (stillCurrent) publish(InlineTvVoiceState(phase, active.id))
    }

    private fun complete(active: Active) {
        if (current !== active) return
        active.controller.close()
        val cancelled = active.cancelled || closed || !valid(active.id)
        val outcome = when {
            cancelled -> InlineTvVoiceOutcome.CANCELLED
            active.failure != null -> InlineTvVoiceOutcome.FAILED
            else -> InlineTvVoiceOutcome.COMPLETED
        }
        current = null
        val finished = InlineTvVoiceState(InlineTvVoicePhase.IDLE, active.id, outcome,
            active.failure.takeUnless { cancelled })
        state = finished
        // Resource ownership must be released after cleanup even when closed UI notifications
        // are intentionally suppressed (for example, Activity recreation).
        onReleased()
        if (!closed) onState(finished)
    }

    private fun publish(next: InlineTvVoiceState) {
        state = next
        if (!closed) onState(next)
    }

    private fun valid(id: String): Boolean = runCatching { isTargetValid(id) }.getOrDefault(false)

    private class Active(val id: String) {
        lateinit var controller: AtvVoiceController
        @Volatile var cancelled = false
        var started = false
        var failure: Throwable? = null
    }
}
