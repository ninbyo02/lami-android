package io.github.ninbyo02.lami.assistant

/** Snapshot taken before listening; never overwrite another draft or conversation. */
data class AssistantComposerSnapshot(
    val chatId: Int?,
    val draft: String,
    val target: String,
    val model: String,
    val localModelPath: String,
    val imageUris: List<String> = emptyList(),
    val hasOtherMedia: Boolean = false,
) {
    fun acceptsTranscript(current: AssistantComposerSnapshot): Boolean =
        chatId != null && draft.isBlank() && imageUris.isEmpty() && !hasOtherMedia && this == current
}

data class AssistantComposerSubmission(
    val requestId: Long,
    val text: String,
    val owner: AssistantComposerSnapshot,
    val screenImageUri: String? = null,
    val screenText: String? = null,
) {
    fun canSubmit(current: AssistantComposerSnapshot, busy: Boolean, latest: Boolean): Boolean =
        !busy && latest && text.isNotBlank() && owner.chatId != null &&
            owner.copy(draft = text, imageUris = listOfNotNull(screenImageUri)) == current

    internal fun ownsScreenAttachment(imageUris: List<String>, hasOtherMedia: Boolean): Boolean =
        !hasOtherMedia && screenImageUri != null && imageUris == listOf(screenImageUri)

    internal fun autoSendDecision(
        current: AssistantComposerSnapshot,
        busy: Boolean,
        latest: Boolean,
        catalogReady: Boolean,
        sendAvailable: Boolean,
    ): AssistantAutoSendDecision = when {
        !latest -> AssistantAutoSendDecision.OBSOLETE
        !canSubmit(current, busy = false, latest = true) -> AssistantAutoSendDecision.KEEP_DRAFT
        busy || !catalogReady -> AssistantAutoSendDecision.WAIT
        !sendAvailable -> AssistantAutoSendDecision.KEEP_DRAFT
        else -> AssistantAutoSendDecision.SEND
    }
}

internal enum class AssistantAutoSendDecision { WAIT, SEND, KEEP_DRAFT, OBSOLETE }
