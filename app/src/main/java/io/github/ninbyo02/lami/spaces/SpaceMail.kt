package io.github.ninbyo02.lami.spaces

internal const val SPACE_INBOX_LIMIT = 15

internal enum class SpaceMailProvider(val tag: String, val displayName: String) {
    GMAIL("gmail", "Gmail"),
    HOTMAIL("hotmail", "Hotmail"),
}

internal data class SpaceMailMessage(
    val id: String,
    val sender: String,
    val subject: String,
    val receivedAt: Long,
    val unread: Boolean,
)

internal data class MailInbox(val historyId: String?, val checkedAt: Long, val messages: List<SpaceMailMessage>)

internal data class MailSnapshot(val account: SpaceAccount, val inbox: MailInbox)

internal interface SpaceMailApi {
    suspend fun snapshot(token: SpaceAccessGrant.Token, expectedAccount: String?, previous: MailInbox?): MailSnapshot
}
