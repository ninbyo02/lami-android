package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.ninbyo02.lami.ui.model.LiveInferenceProgress

/**
 * Single owner for generation-session state transitions.
 *
 * Persistence stays in [AssistantMessageLifecycleCoordinator]; this controller
 * prevents UI/backend callbacks from inventing their own lifecycle rules.
 */
internal class AssistantGenerationSessionController {
    var session: AssistantGenerationSession? = null
        private set
    var inferenceProgress by mutableStateOf<LiveInferenceProgress?>(null)
        private set

    fun start(requestId: Long, chatId: Int): AssistantGenerationSession {
        val next = AssistantGenerationSession(requestId = requestId, chatId = chatId)
        inferenceProgress = null
        session = next
        return next
    }

    fun beginInferenceMeasurement(startedAtMs: Long): LiveInferenceProgress =
        LiveInferenceProgress(startedAtMs).also { inferenceProgress = it }

    fun claimMessage(messageId: Int): AssistantGenerationSession? =
        session?.claimMessage(messageId)?.also { session = it }

    fun setStreamingOwner(owner: AssistantGenerationSession.StreamingOwner): AssistantGenerationSession? =
        session?.withStreamingOwner(owner)?.also { session = it }

    fun beginFinalizing(): AssistantGenerationSession? =
        session?.beginFinalizing()?.also { session = it }

    fun complete(messageId: Int): AssistantGenerationSession? =
        session?.complete(messageId)?.also { session = it }

    /** Native completion can release the streaming UI before later delivery/cleanup callbacks. */
    fun messageIdForFinalization(chatId: Int, streamingMessageId: Int?): Int? =
        streamingMessageId ?: session?.takeIf {
            it.chatId == chatId && it.streamingOwner == AssistantGenerationSession.StreamingOwner.NPU_NATIVE
        }?.messageId

    fun cancel(): AssistantGenerationSession? =
        session?.cancel()?.also { session = it }

    fun fail(): AssistantGenerationSession? =
        session?.fail()?.also { session = it }

    fun ownedMessageId(uiMessageId: Int?): Int? = uiMessageId ?: session?.messageId

    fun acceptsStreamingUpdate(requestId: Long? = null): Boolean {
        val current = session ?: return true
        return (requestId == null || current.requestId == requestId) &&
            current.acceptsStreamingUpdate
    }

    fun clearTerminal() {
        if (session?.isTerminal == true) session = null
    }
}
