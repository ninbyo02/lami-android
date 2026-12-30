package io.github.ninbyo02.lami.assistant

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordDetection

data class IntegratedAssistantRequest(
    val id: Long,
    val autoSubmit: Boolean,
    val fromWakeWord: Boolean = false,
    val recognizedCommand: String? = null,
    val screen: AssistantScreenContext? = null,
)

data class IntegratedAssistantRequestState(
    val latestId: Long = 0L,
    val latestRequestCancelled: Boolean = false,
    val pending: IntegratedAssistantRequest? = null,
    val active: IntegratedAssistantRequest? = null,
    val status: String? = null,
    /** Only this settled navigation entry may start or own the capture. */
    val captureDestinationId: String? = null,
) {
    val isBusy: Boolean get() = pending != null || active != null
    val isCapturing: Boolean get() = active != null

    internal fun isCaptureDestination(destinationId: String?): Boolean =
        destinationId != null && captureDestinationId == destinationId
}

/**
 * Process-local hand-off from an explicit assistant invocation to the visible chat.
 * A newer invocation invalidates the previous capture; requests are never persisted
 * and cannot start recording after the process has been recreated.
 */
object IntegratedAssistantRequests {
    private val queue = IntegratedAssistantRequestQueue()

    val state: StateFlow<IntegratedAssistantRequestState> = queue.state

    fun request(autoSubmit: Boolean = false, screen: AssistantScreenContext? = null): IntegratedAssistantRequest =
        queue.request(autoSubmit, screen = screen)
    internal fun requestFromWakeWord(detection: WakeWordDetection, screen: AssistantScreenContext? = null): IntegratedAssistantRequest =
        queue.request(autoSubmit = true, fromWakeWord = true, recognizedCommand = detection.command, screen = screen)
    fun isLatest(id: Long): Boolean = queue.isLatest(id)
    fun cancel(id: Long): Boolean = queue.cancel(id)
    fun cancelLatest(): Boolean = queue.cancelLatest()

    internal fun cancelIfInFlight(id: Long): Boolean = queue.cancelIfInFlight(id)
    internal fun cancelForDestination(id: Long, destinationId: String?): Boolean = queue.cancelForDestination(id, destinationId)
    internal fun markDestinationReady(id: Long, destinationId: String): Boolean = queue.markDestinationReady(id, destinationId)
    internal fun claim(id: Long, destinationId: String?): IntegratedAssistantRequest? = queue.claim(id, destinationId)
    internal fun updateStatus(id: Long, status: String) = queue.updateStatus(id, status)
    internal fun finish(id: Long): Boolean = queue.finish(id)
}

/** Pure request ownership logic, independently testable without Android services. */
internal class IntegratedAssistantRequestQueue {
    private val mutableState = MutableStateFlow(IntegratedAssistantRequestState())
    val state: StateFlow<IntegratedAssistantRequestState> = mutableState.asStateFlow()

    @Synchronized
    fun request(autoSubmit: Boolean, fromWakeWord: Boolean = false, recognizedCommand: String? = null,
        screen: AssistantScreenContext? = null): IntegratedAssistantRequest {
        val request = IntegratedAssistantRequest(mutableState.value.latestId + 1L, autoSubmit, fromWakeWord, recognizedCommand, screen)
        mutableState.value = IntegratedAssistantRequestState(
            latestId = request.id,
            pending = request,
            status = "音声入力を開いています…",
        )
        return request
    }

    @Synchronized
    fun markDestinationReady(id: Long, destinationId: String): Boolean {
        val current = mutableState.value
        if (current.pending?.id != id) return false
        mutableState.value = current.copy(captureDestinationId = destinationId)
        return true
    }

    @Synchronized
    fun claim(id: Long, destinationId: String?): IntegratedAssistantRequest? {
        val current = mutableState.value
        if (!current.isCaptureDestination(destinationId)) return null
        val request = current.pending?.takeIf { it.id == id } ?: return null
        mutableState.value = current.copy(
            pending = null,
            active = request,
            status = "音声入力を準備しています…",
        )
        return request
    }

    @Synchronized
    fun updateStatus(id: Long, status: String) {
        val current = mutableState.value
        if (current.pending?.id == id || current.active?.id == id) {
            mutableState.value = current.copy(status = status)
        }
    }

    @Synchronized
    fun finish(id: Long): Boolean {
        val current = mutableState.value
        if (current.pending?.id != id && current.active?.id != id) return false
        mutableState.value = IntegratedAssistantRequestState(latestId = current.latestId)
        return true
    }

    /** Explicit user cancellation also invalidates a completed, not-yet-submitted transcript. */
    @Synchronized
    fun cancel(id: Long): Boolean {
        val current = mutableState.value
        if (id == 0L || current.latestId != id || current.latestRequestCancelled) return false
        mutableState.value = IntegratedAssistantRequestState(
            latestId = current.latestId,
            latestRequestCancelled = true,
        )
        return true
    }

    @Synchronized
    fun cancelLatest(): Boolean = cancel(mutableState.value.latestId)

    /** Screen effects can cancel only the request assigned to their navigation entry. */
    @Synchronized
    fun cancelForDestination(id: Long, destinationId: String?): Boolean {
        if (!mutableState.value.isCaptureDestination(destinationId)) return false
        return cancelIfInFlight(id)
    }

    /** Disposal after normal completion must leave the transcript eligible for submission. */
    @Synchronized
    fun cancelIfInFlight(id: Long): Boolean {
        val current = mutableState.value
        if (current.pending?.id != id && current.active?.id != id) return false
        return cancel(id)
    }

    @Synchronized
    fun isLatest(id: Long): Boolean = id != 0L && mutableState.value.let {
        it.latestId == id && !it.latestRequestCancelled
    }
}
