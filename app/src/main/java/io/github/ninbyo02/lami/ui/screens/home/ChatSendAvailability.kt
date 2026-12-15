package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.api.SERVER_SELECTION_REQUIRED_MESSAGE
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.util.validateUrlFormat
import io.github.ninbyo02.lami.viewmodels.LamiStatus

internal data class ChatSendAvailability(
    val enabled: Boolean,
    val blockedReason: ChatSendBlockedReason? = null,
)

internal enum class ChatSendBlockedReason {
    EMPTY_INPUT,
    LOCAL_MODEL_MISSING,
    LOCAL_HISTORY_LOADING,
    LOCAL_IMAGE_CLEANUP_PENDING,
    SERVER_MISSING,
    SERVER_URL_INVALID,
    SERVER_MODEL_MISSING,
}

internal data class EmptyChatUiState(
    val title: String,
    val supportingText: String,
    val action: EmptyChatAction?,
    val useOfflineLoop: Boolean,
    val serverStatus: LamiStatus? = null,
) {
    val message: String get() = "$title\n$supportingText"
}

internal enum class EmptyChatAction(val label: String) {
    SET_UP_LOCAL_MODEL("モデルを選択"),
    SET_UP_SERVER("接続先を設定"),
    SELECT_SERVER_MODEL("モデルを選択"),
    REFRESH_SERVER_MODELS("モデル一覧を更新"),
}

internal fun resolveEmptyChatUiState(
    selectedInferenceTarget: InferenceTarget,
    selectedServerModel: String?,
    selectedLocalModelPath: String?,
    serverUrl: String?,
    hasAvailableServerModels: Boolean = false,
    isLoadingServerModels: Boolean = false,
    serverModelLookupFailed: Boolean = false,
): EmptyChatUiState {
    val welcome = EmptyChatUiState(
        title = "ラミィがお手伝いします",
        supportingText = "今日は何をしましょうか？",
        action = null,
        useOfflineLoop = false,
    )
    return when (selectedInferenceTarget) {
        InferenceTarget.LOCAL -> if (!selectedLocalModelPath.isNullOrBlank()) welcome else {
            EmptyChatUiState(
                title = "モデルの準備が必要です",
                supportingText = "設定から使用するモデルを選んでください",
                action = EmptyChatAction.SET_UP_LOCAL_MODEL,
                useOfflineLoop = true,
            )
        }
        InferenceTarget.SERVER -> when {
            !validateUrlFormat(serverUrl.orEmpty()).isValid -> EmptyChatUiState(
                title = "接続先の設定が必要です",
                supportingText = SERVER_SELECTION_REQUIRED_MESSAGE,
                action = EmptyChatAction.SET_UP_SERVER,
                useOfflineLoop = true,
            )
            !selectedServerModel.isNullOrBlank() -> welcome
            isLoadingServerModels -> EmptyChatUiState(
                title = "モデル一覧を取得しています",
                supportingText = "サーバーに問い合わせています",
                action = null,
                useOfflineLoop = false,
                serverStatus = LamiStatus.CONNECTING,
            )
            hasAvailableServerModels -> EmptyChatUiState(
                title = "モデルを選択してください",
                supportingText = "サーバーで利用するモデルを選べます",
                action = EmptyChatAction.SELECT_SERVER_MODEL,
                useOfflineLoop = false,
            )
            else -> EmptyChatUiState(
                title = if (serverModelLookupFailed) "モデル一覧を取得できませんでした" else "モデル一覧を確認してください",
                supportingText = "サーバーのモデル一覧を再取得できます",
                action = EmptyChatAction.REFRESH_SERVER_MODELS,
                useOfflineLoop = false,
                serverStatus = if (serverModelLookupFailed) LamiStatus.ERROR else LamiStatus.NO_MODELS,
            )
        }
    }
}

internal fun resolveChatSendAvailability(
    selectedInferenceTarget: InferenceTarget,
    selectedServerModel: String?,
    selectedLocalModelPath: String?,
    serverUrl: String?,
    hasPromptText: Boolean,
    hasImageInput: Boolean,
    isInferenceRunning: Boolean,
    localChatHistoryReady: Boolean = true,
    localImageCleanupPending: Boolean = false,
): ChatSendAvailability {
    if (selectedInferenceTarget == InferenceTarget.LOCAL && localImageCleanupPending) {
        return ChatSendAvailability(false, ChatSendBlockedReason.LOCAL_IMAGE_CLEANUP_PENDING)
    }
    if (isInferenceRunning) {
        return ChatSendAvailability(enabled = true)
    }
    if (!hasPromptText && !hasImageInput) {
        return ChatSendAvailability(
            enabled = false,
            blockedReason = ChatSendBlockedReason.EMPTY_INPUT,
        )
    }

    return when (selectedInferenceTarget) {
        InferenceTarget.LOCAL -> {
            if (!localChatHistoryReady) {
                return ChatSendAvailability(false, ChatSendBlockedReason.LOCAL_HISTORY_LOADING)
            }
            if (!selectedLocalModelPath.isNullOrBlank()) {
                ChatSendAvailability(enabled = true)
            } else {
                ChatSendAvailability(
                    enabled = false,
                    blockedReason = ChatSendBlockedReason.LOCAL_MODEL_MISSING,
                )
            }
        }

        InferenceTarget.SERVER -> {
            val normalizedServerUrl = serverUrl.orEmpty().trim()
            when {
                normalizedServerUrl.isBlank() -> ChatSendAvailability(
                    enabled = false,
                    blockedReason = ChatSendBlockedReason.SERVER_MISSING,
                )

                !validateUrlFormat(normalizedServerUrl).isValid -> ChatSendAvailability(
                    enabled = false,
                    blockedReason = ChatSendBlockedReason.SERVER_URL_INVALID,
                )

                selectedServerModel.isNullOrBlank() -> ChatSendAvailability(
                    enabled = false,
                    blockedReason = ChatSendBlockedReason.SERVER_MODEL_MISSING,
                )

                else -> ChatSendAvailability(enabled = true)
            }
        }
    }
}

internal fun chatSendBlockedSnackbarMessage(reason: ChatSendBlockedReason?): String = when (reason) {
    ChatSendBlockedReason.LOCAL_MODEL_MISSING -> "ローカルモデルを選択してください"
    ChatSendBlockedReason.LOCAL_HISTORY_LOADING -> "会話の読み込みが終わるまでお待ちください"
    ChatSendBlockedReason.LOCAL_IMAGE_CLEANUP_PENDING -> "画像推論の終了処理が完了するまでお待ちください"
    ChatSendBlockedReason.SERVER_MISSING -> SERVER_SELECTION_REQUIRED_MESSAGE
    ChatSendBlockedReason.SERVER_URL_INVALID -> "サーバーURLを設定してください"
    ChatSendBlockedReason.SERVER_MODEL_MISSING -> "モデルを選択してください"
    ChatSendBlockedReason.EMPTY_INPUT,
    null -> "メッセージを入力してください"
}

internal fun shouldShowTransientAssistantRow(
    currentChatId: Int?,
    isInferenceRunning: Boolean,
    @Suppress("UNUSED_PARAMETER") streamingAssistantMessageId: Int?,
    streamingResponseText: String?,
    lastPersistedStreamingAssistantText: String?,
): Boolean {
    if (currentChatId == null) return false
    if (!isInferenceRunning) return false
    val transient = streamingResponseText?.trim().orEmpty()
    if (transient.isBlank()) return false
    val persisted = lastPersistedStreamingAssistantText?.trim().orEmpty()
    if (persisted.isNotBlank() && transient == persisted) return false
    return true
}

internal fun hasFinalizedAssistantMessage(messages: List<Message>, messageId: Int?): Boolean =
    messageId != null && messages.any { message ->
        message.messageID == messageId && !message.isSendbyMe && message.status in MessageStatus.TERMINAL
    }

internal fun shouldShowPendingLocalUserMessage(
    currentChatId: Int?,
    pendingLocalUserMessageText: String?,
    latestPersistedUserMessageText: String?,
): Boolean {
    if (currentChatId == null) return false
    val normalizedPendingText = pendingLocalUserMessageText?.trim().orEmpty()
    if (normalizedPendingText.isBlank()) return false
    return normalizedPendingText != latestPersistedUserMessageText?.trim()
}

internal fun stableChatMessageKey(
    messages: List<io.github.ninbyo02.lami.db.entity.Message>,
    index: Int,
): String {
    val message = messages[index]
    if (!message.isSendbyMe) {
        return message.messageID.takeIf { it != 0 }?.let { "message-$it" }
            ?: "assistant-${message.chatId}-$index-${message.message.hashCode()}"
    }

    val normalizedText = message.message.trim()
    val sameTextOccurrence = messages
        .take(index + 1)
        .count { candidate ->
            candidate.isSendbyMe && candidate.message.trim() == normalizedText
        }
    // User rows deliberately do not depend on messageID. The pending row has ID 0,
    // then Room replaces it with an auto-generated ID; keeping this key stable avoids
    // Compose disposing/recreating the bubble at a visibly different position.
    return "user-${message.chatId}-${normalizedText.hashCode()}-$sameTextOccurrence"
}

internal sealed interface ChatScrollDecision {
    data object None : ChatScrollDecision
    data class Item(val index: Int) : ChatScrollDecision
}

internal fun resolveChatAppendScrollDecision(
    previousMessages: List<io.github.ninbyo02.lami.db.entity.Message>,
    currentMessages: List<io.github.ninbyo02.lami.db.entity.Message>,
    isNearBottom: Boolean,
    autoFollowEnabled: Boolean,
): ChatScrollDecision {
    if (currentMessages.isEmpty()) return ChatScrollDecision.None

    val previousUserCount = previousMessages.count { it.isSendbyMe }
    val currentUserCount = currentMessages.count { it.isSendbyMe }
    if (currentUserCount > previousUserCount) {
        val latestUserIndex = currentMessages.indexOfLast { it.isSendbyMe }
        return if (latestUserIndex >= 0) {
            ChatScrollDecision.Item(latestUserIndex)
        } else {
            ChatScrollDecision.None
        }
    }

    val previousKeys = previousMessages.indices.map {
        stableChatMessageKey(previousMessages, it)
    }
    val currentKeys = currentMessages.indices.map {
        stableChatMessageKey(currentMessages, it)
    }
    if (previousKeys == currentKeys) return ChatScrollDecision.None

    return if (
        currentMessages.size > previousMessages.size &&
        isNearBottom &&
        autoFollowEnabled
    ) {
        ChatScrollDecision.Item(currentMessages.lastIndex)
    } else {
        ChatScrollDecision.None
    }
}

internal fun shouldShowLocalRespondingPlaceholder(
    isLocalRunning: Boolean,
    localStopRequested: Boolean,
    streamingAssistantMessageId: Int?,
    localStreamingResponseText: String?,
    showDelayedPlaceholder: Boolean,
): Boolean {
    // Keep local/NPU chat visually aligned with the server route: do not add a
    // separate "応答中..." bubble while waiting. The assistant row appears when
    // real text is available via the transient/streaming path.
    return false
}
