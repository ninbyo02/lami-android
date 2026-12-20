package io.github.ninbyo02.lami.spaces

import java.nio.charset.Charset
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

private data class GmailProfile(val account: String, val historyId: String)

internal class GmailApi(client: OkHttpClient = SpaceDataHttp.client) : SpaceMailApi {
    private val http = SpaceDataHttp(client, SpaceConnectionIssue.SETUP_REQUIRED)

    override suspend fun snapshot(token: SpaceAccessGrant.Token, expectedAccount: String?, previous: MailInbox?): MailSnapshot {
        val profile = profile(token.value)
        if (expectedAccount != null && expectedAccount != profile.account) throw SpaceConnectionFailure(SpaceConnectionIssue.SIGN_IN_REQUIRED)
        val messages = previous?.takeIf { it.historyId == profile.historyId }?.messages ?: inbox(token.value)
        return MailSnapshot(SpaceAccount(profile.account), MailInbox(profile.historyId, System.currentTimeMillis(), messages))
    }

    private suspend fun profile(token: String): GmailProfile {
        val url = endpoint("profile").addQueryParameter("fields", "emailAddress,historyId").build()
        val json = requireNotNull(http.get(url, token))
        val email = json.getString("emailAddress").trim().lowercase(Locale.ROOT)
        val historyId = json.getString("historyId")
        if (email.isBlank() || historyId.isBlank()) throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
        return GmailProfile(email, historyId)
    }

    suspend fun inbox(token: String): List<SpaceMailMessage> = coroutineScope {
        val url = endpoint("messages")
            .addQueryParameter("labelIds", "INBOX")
            .addQueryParameter("maxResults", SPACE_INBOX_LIMIT.toString())
            .addQueryParameter("fields", "messages(id)")
            .build()
        val list = http.get(url, token)?.optJSONArray("messages") ?: return@coroutineScope emptyList()
        val ids = (0 until list.length()).map { list.getJSONObject(it).getString("id") }
            .distinct().take(SPACE_INBOX_LIMIT)
        ids.map { id -> async { message(token, id) } }.awaitAll().filterNotNull()
            .sortedByDescending(SpaceMailMessage::receivedAt)
    }

    private suspend fun message(token: String, id: String): SpaceMailMessage? {
        if (id.isBlank() || id == "." || id == "..") throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
        val url = endpoint("messages").addPathSegment(id)
            .addQueryParameter("format", "metadata")
            .addQueryParameter("metadataHeaders", "From")
            .addQueryParameter("metadataHeaders", "Subject")
            .addQueryParameter("fields", "internalDate,labelIds,payload(headers(name,value))")
            .build()
        val json = http.get(url, token, allowMissing = true) ?: return null
        val labels = json.optJSONArray("labelIds") ?: return null
        val labelIds = (0 until labels.length()).map { labels.getString(it) }
        // The message can be archived or deleted between listing and reading its headers.
        if ("INBOX" !in labelIds) return null
        val headers = json.optJSONObject("payload")?.optJSONArray("headers")
        val values = if (headers == null) emptyMap() else (0 until headers.length()).associate { index ->
            val header = headers.getJSONObject(index)
            header.getString("name").lowercase(Locale.ROOT) to displayMailHeader(header.optString("value"))
        }
        return SpaceMailMessage(id, values["from"].orEmpty(), values["subject"].orEmpty(), json.getLong("internalDate"), "UNREAD" in labelIds)
    }

    private fun endpoint(resource: String) = "https://gmail.googleapis.com/gmail/v1/users/me/".toHttpUrl()
        .newBuilder().addPathSegment(resource)
}

private val encodedMailWord = Regex("""=\?([^?\s]+)\?([bBqQ])\?([^?\s]+)\?=""")
private val quotedMailByte = Regex("""=[0-9a-fA-F]{2}|_""")

private fun displayMailHeader(header: String): String {
    val input = header.take(8192)
    return displayMailText(buildString {
        var offset = 0
        var previousEncoded = false
        for (word in encodedMailWord.findAll(input)) {
            val value = try {
                val (charset, encoding, data) = word.destructured
                val bytes = if (encoding.equals("B", ignoreCase = true)) {
                    Base64.getDecoder().decode(data)
                } else {
                    quotedMailByte.replace(data) { byte ->
                        if (byte.value == "_") " " else byte.value.substring(1).toInt(16).toChar().toString()
                    }.toByteArray(Charsets.ISO_8859_1)
                }
                String(bytes, Charset.forName(charset))
            } catch (_: IllegalArgumentException) {
                null
            }
            val between = input.substring(offset, word.range.first)
            // RFC 2047 folding whitespace between two encoded words is not displayed.
            if (value == null || !previousEncoded || between.isNotBlank()) append(between)
            append(value ?: word.value)
            previousEncoded = value != null
            offset = word.range.last + 1
        }
        append(input.substring(offset))
    })
}
