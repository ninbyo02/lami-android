package io.github.ninbyo02.lami.spaces

import java.time.Instant
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

internal class HotmailApi(client: OkHttpClient = SpaceDataHttp.client) : SpaceMailApi {
    private val http = SpaceDataHttp(client, SpaceConnectionIssue.SIGN_IN_REQUIRED)

    override suspend fun snapshot(token: SpaceAccessGrant.Token, expectedAccount: String?, previous: MailInbox?): MailSnapshot {
        val account = token.account ?: throw SpaceConnectionFailure(SpaceConnectionIssue.SIGN_IN_REQUIRED)
        if (expectedAccount != null && account.id != expectedAccount) throw SpaceConnectionFailure(SpaceConnectionIssue.SIGN_IN_REQUIRED)
        val json = requireNotNull(http.get(inboxUrl, token.value))
        val values = json.getJSONArray("value")
        val messages = (0 until minOf(values.length(), SPACE_INBOX_LIMIT)).map { index ->
            val mail = values.getJSONObject(index)
            val from = mail.optJSONObject("from")?.optJSONObject("emailAddress")
            val name = displayMailText(from?.optString("name").orEmpty())
            val address = displayMailText(from?.optString("address").orEmpty())
            val sender = if (name.isNotBlank() && address.isNotBlank() && name != address) "$name <$address>" else name.ifBlank { address }
            SpaceMailMessage(
                id = mail.getString("id"),
                sender = sender,
                subject = displayMailText(mail.optString("subject")),
                receivedAt = Instant.parse(mail.getString("receivedDateTime")).toEpochMilli(),
                unread = !mail.getBoolean("isRead"),
            )
        }.distinctBy(SpaceMailMessage::id).sortedByDescending(SpaceMailMessage::receivedAt)
        return MailSnapshot(account, MailInbox(null, System.currentTimeMillis(), messages))
    }

    companion object {
        private val inboxUrl = "https://graph.microsoft.com/v1.0/me/mailFolders/inbox/messages".toHttpUrl()
            .newBuilder()
            .addQueryParameter("\$select", "id,from,subject,receivedDateTime,isRead")
            .addQueryParameter("\$orderby", "receivedDateTime desc")
            .addQueryParameter("\$top", SPACE_INBOX_LIMIT.toString())
            .build()
    }
}
