package io.github.ninbyo02.lami.spaces

import android.app.Activity
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SpaceHotmailTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun requestsOnlyRecentInboxMetadataFromGraph() = runBlocking {
        val fixture = Mailbox()
        val result = fixture.api.snapshot(FixtureAuthorization().token(), expectedAccount = null, previous = null)
        val request = fixture.requests.single()
        assertEquals("GET", request.method)
        assertEquals("graph.microsoft.com", request.url.host)
        assertEquals("/v1.0/me/mailFolders/inbox/messages", request.url.encodedPath)
        assertEquals("id,from,subject,receivedDateTime,isRead", request.url.queryParameter("\$select"))
        assertEquals("receivedDateTime desc", request.url.queryParameter("\$orderby"))
        assertEquals("15", request.url.queryParameter("\$top"))
        assertEquals(ACCOUNT, result.account)
        assertEquals(listOf("latest", "older"), result.inbox.messages.map(SpaceMailMessage::id))
        val latest = result.inbox.messages.first()
        assertEquals("Fixture <sender@example.invalid>", latest.sender)
        assertEquals("新着メール", latest.subject)
        assertEquals(Instant.parse("2026-12-16T02:10:00.123Z").toEpochMilli(), latest.receivedAt)
        assertEquals(listOf(true, false), result.inbox.messages.map(SpaceMailMessage::unread))
    }

    @Test fun renewsARejectedTokenAndRetainsTheAccountLabelAcrossRestarts() = runBlocking {
        val fixture = Mailbox()
        val authorization = FixtureAuthorization()
        val scheduled = mutableListOf<Boolean>()
        val repository = SpaceMailRepository(folder.root, authorization, fixture.api, schedule = { scheduled += it },
            foregroundIntervalMillis = 1)
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        repository.connect(first, authorization.token())
        repository.connect(second, authorization.token())

        fixture.subject = "予定が変わりました"
        fixture.rejectFirstToken = true
        repository.refreshConnected()
        assertEquals(listOf(false, true), authorization.renewals)
        assertEquals("予定が変わりました", repository.observe(second).first().inbox?.messages?.first()?.subject)
        val reopened = SpaceMailRepository(folder.root, authorization, fixture.api, schedule = {})
        reopened.load()
        assertEquals(ACCOUNT, reopened.observe(second).first().account)

        repository.disconnect(first)
        assertEquals(true, scheduled.last())
        assertEquals(emptyList<String>(), authorization.forgotten)
        repository.disconnect(second)
        assertEquals(false, scheduled.last())
        assertEquals(listOf(ACCOUNT.id), authorization.forgotten)
        assertNull(repository.observe(second).first().inbox)
    }

    @Test fun doesNotReadMailIfMicrosoftReturnsADifferentAccount() = runBlocking {
        val authorization = FixtureAuthorization()
        val fixture = Mailbox()
        val repository = SpaceMailRepository(folder.root, authorization, fixture.api, schedule = {})
        val space = UUID.randomUUID().toString()
        repository.connect(space, authorization.token())
        fixture.requests.clear()
        authorization.account = SpaceAccount("other-account", "other@example.invalid")

        repository.refresh(ACCOUNT.id, force = true)

        assertEquals(emptyList<Request>(), fixture.requests)
        val panel = repository.observe(space).first()
        assertEquals(ACCOUNT, panel.account)
        assertEquals(SpaceConnectionIssue.SIGN_IN_REQUIRED, panel.issue)
        assertNull(panel.inbox)
    }

    private class FixtureAuthorization : SpaceAuthorization {
        var account = ACCOUNT
        val renewals = mutableListOf<Boolean>()
        val forgotten = mutableListOf<String>()

        fun token(renewed: Boolean = false) = SpaceAccessGrant.Token(if (renewed) "renewed" else "fixture", account)
        override suspend fun authorize(activity: Activity) = token()
        override suspend fun renew(accountId: String, rejectedToken: SpaceAccessGrant.Token?): SpaceAccessGrant.Token {
            val renewed = rejectedToken != null
            renewals += renewed
            return token(renewed)
        }
        override suspend fun forget(accountId: String) {
            forgotten += accountId
        }
    }

    private class Mailbox {
        @Volatile var subject = "新着メール"
        @Volatile var rejectFirstToken = false
        val requests = CopyOnWriteArrayList<Request>()
        val api = HotmailApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val rejected = rejectFirstToken && request.header("Authorization") != "Bearer renewed"
            val body = JSONObject().put("value", JSONArray()
                .put(mail("older", "以前のメール", "2026-12-15T01:00:00Z", true))
                .put(mail("latest", subject, "2026-12-16T02:10:00.123Z", false)))
            Response.Builder().request(request).protocol(Protocol.HTTP_2)
                .code(if (rejected) 401 else 200).message("fixture")
                .body(body.toString().toResponseBody("application/json".toMediaType())).build()
        }.build())

        private fun mail(id: String, subject: String, date: String, read: Boolean): JSONObject {
            val address = JSONObject().put("name", "Fixture").put("address", "sender@example.invalid")
            return JSONObject().put("id", id).put("subject", subject).put("receivedDateTime", date).put("isRead", read)
                .put("from", JSONObject().put("emailAddress", address))
        }
    }

    companion object {
        private val ACCOUNT = SpaceAccount("hotmail-account-id", "hotmail-fixture@example.invalid")
    }
}
