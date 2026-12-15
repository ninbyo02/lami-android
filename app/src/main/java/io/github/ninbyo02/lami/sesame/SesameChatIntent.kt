package io.github.ninbyo02.lami.sesame

internal enum class SesameChatRequest { OPEN, STATUS, LOCK, UNLOCK }

internal data class SesameChatEntry(
    val request: SesameChatRequest,
    val targetName: String?,
    val forceConfirmation: Boolean = false,
    val confirmedInConversation: Boolean = false,
)

/** Compatibility entry points. A match is an intent, never proof of a physical lock state. */
internal fun sesameChatEntry(text: String): SesameChatEntry? =
    sesameConversationIntent(text).toChatEntry()

internal fun sesameChatRequest(text: String): SesameChatRequest? = sesameChatEntry(text)?.request
