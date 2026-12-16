package io.github.ninbyo02.lami.spaces

import android.app.Activity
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SpaceGmailTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun listsOnlyInboxMetadataAndDecodesMailHeaders() = runBlocking {
        val fixture = Mailbox()
        val messages = fixture.api.inbox("fixture-token")
        assertEquals(listOf("second", "first"), messages.map(SpaceMailMessage::id))
        assertEquals("予約のお知らせ", messages.first().subject)
        assertEquals("Test sender <sender@example.invalid>", messages.first().sender)
        assertEquals(listOf(true, false), messages.map(SpaceMailMessage::unread))
        val list = fixture.requests.single { it.url.encodedPath.endsWith("/messages") }
        assertEquals(listOf("INBOX"), list.url.queryParameterValues("labelIds"))
        assertEquals("15", list.url.queryParameter("maxResults"))
        for (request in fixture.requests - list) {
            assertEquals("GET", request.method)
            assertEquals("gmail.googleapis.com", request.url.host)
            assertEquals("metadata", request.url.queryParameter("format"))
            assertEquals(listOf("From", "Subject"), request.url.queryParameterValues("metadataHeaders"))
            assertTrue(request.url.queryParameter("fields")?.contains("headers(name,value)") == true)
        }
    }

    @Test fun sharesRefreshesAcrossSpacesAndDropsTheInboxWhenTheLastSpaceDisconnects() = runBlocking {
        val fixture = Mailbox()
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val scheduled = mutableListOf<Boolean>()
        val repository = SpaceMailRepository(folder.root, LocalGrant, fixture.api, schedule = { scheduled += it }, foregroundIntervalMillis = 1)
        val token = SpaceAccessGrant.Token("fixture-token")
        repository.connect(first, token)
        repository.connect(second, token)
        assertEquals("予約のお知らせ", repository.observe(first).first().inbox?.messages?.first()?.subject)
        fixture.requests.clear()
        repository.refresh(ACCOUNT, force = true)
        assertEquals(listOf("/gmail/v1/users/me/profile"), fixture.requests.map { it.url.encodedPath })

        fixture.history = "22"
        fixture.subject = "Updated agenda"
        repository.refreshConnected()
        assertEquals("Updated agenda", repository.observe(second).first().inbox?.messages?.first()?.subject)
        repository.disconnect(first)
        assertTrue(scheduled.last())
        assertNull(repository.observe(first).first().inbox)
        val reopened = SpaceMailRepository(folder.root, LocalGrant, fixture.api, schedule = {})
        reopened.load()
        assertEquals("Updated agenda", reopened.observe(second).first().inbox?.messages?.first()?.subject)
        repository.disconnect(second)
        assertEquals(false, scheduled.last())
        assertTrue(folder.root.resolve("inboxes.json").readText().contains("\"inboxes\":{}"))
    }

    @Test fun hidesThePreviousInboxIfTheAuthorizedAccountChanges() = runBlocking {
        val fixture = Mailbox()
        val repository = SpaceMailRepository(folder.root, LocalGrant, fixture.api, schedule = {})
        val space = UUID.randomUUID().toString()
        repository.connect(space, SpaceAccessGrant.Token("fixture-token"))
        fixture.requests.clear()
        fixture.account = "different@example.invalid"
        repository.refresh(ACCOUNT, force = true)
        val panel = repository.observe(space).first()
        assertEquals(SpaceAccount(ACCOUNT), panel.account)
        assertEquals(SpaceConnectionIssue.SIGN_IN_REQUIRED, panel.issue)
        assertNull(panel.inbox)
        assertEquals("/gmail/v1/users/me/profile", fixture.requests.single().url.encodedPath)
    }

    @Test fun opensAnInboxSavedBeforeHotmailWasAdded() = runBlocking {
        val space = UUID.randomUUID().toString()
        folder.root.resolve("inboxes.json").writeText(
            """{"links":{"$space":"$ACCOUNT"},"inboxes":{"$ACCOUNT":{"historyId":"11","checkedAt":300,"messages":[{"id":"old","sender":"Previous sender","subject":"Previous mail","receivedAt":200,"unread":true}]}}}"""
        )
        val repository = SpaceMailRepository(folder.root, LocalGrant, Mailbox().api, schedule = {})
        repository.load()
        val panel = repository.observe(space).first()
        assertEquals(SpaceAccount(ACCOUNT), panel.account)
        assertEquals("Previous mail", panel.inbox?.messages?.single()?.subject)
    }

    private class Mailbox {
        @Volatile var subject = "=?UTF-8?B?5LqI57SE44Gu?= =?UTF-8?B?44GK55+l44KJ44Gb?="
        @Volatile var history = "11"
        @Volatile var account = ACCOUNT
        val requests = CopyOnWriteArrayList<Request>()
        val api = GmailApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val lastPath = request.url.pathSegments.last()
            val body = when (lastPath) {
                "profile" -> """{"emailAddress":"$account","historyId":"$history"}"""
                "messages" -> """{"messages":[{"id":"first"},{"id":"second"},{"id":"archived"},{"id":"gone"}]}"""
                "second" -> message("INBOX", "UNREAD", subject = subject)
                "first" -> message("INBOX", subject = "Older", date = 200)
                "archived" -> message("SENT", subject = "Hidden")
                "gone" -> "{}"
                else -> error("Unexpected Gmail API path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_2)
                .code(if (lastPath == "gone") 404 else 200).message(lastPath)
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build())

        private fun message(vararg labels: String, subject: String, date: Int = 300): String {
            val labelList = labels.joinToString(",") { "\"$it\"" }
            return """{"internalDate":"$date","labelIds":[$labelList],"payload":{"headers":[{"name":"From","value":"Test sender <sender@example.invalid>"},{"name":"Subject","value":"$subject"}]}}"""
        }
    }

    private object LocalGrant : SpaceAuthorization {
        override suspend fun authorize(activity: Activity) = SpaceAccessGrant.Token("fixture-token")
        override suspend fun renew(accountId: String, rejectedToken: SpaceAccessGrant.Token?) = SpaceAccessGrant.Token("fixture-token")
    }

    companion object {
        private const val ACCOUNT = "inbox@example.invalid"
    }
}
