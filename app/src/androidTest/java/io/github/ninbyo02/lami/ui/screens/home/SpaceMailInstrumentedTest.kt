package io.github.ninbyo02.lami.ui.screens.home

import android.app.Activity
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.spaces.GmailApi
import io.github.ninbyo02.lami.spaces.HotmailApi
import io.github.ninbyo02.lami.spaces.SpaceGmailSyncJob
import io.github.ninbyo02.lami.spaces.SpaceHotmailSyncJob
import io.github.ninbyo02.lami.spaces.SpaceAccount
import io.github.ninbyo02.lami.spaces.SpaceAuthorization
import io.github.ninbyo02.lami.spaces.SpaceConnectionFailure
import io.github.ninbyo02.lami.spaces.SpaceAccessGrant
import io.github.ninbyo02.lami.spaces.SpaceConnectionIssue
import io.github.ninbyo02.lami.spaces.SpaceMailProvider
import io.github.ninbyo02.lami.spaces.SpaceMailRepository
import io.github.ninbyo02.lami.spaces.SpaceNativePanel
import io.github.ninbyo02.lami.spaces.SpaceMailSyncJob
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpaceMailInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun connectsBothInboxesAndUpdatesAndDisconnectsHotmailIndependently() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("mailSandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "space-mail-fixture-").toFile()
        val spaceId = UUID.randomUUID().toString()
        val gmailProvider = SpaceMailProvider.GMAIL
        val hotmailProvider = SpaceMailProvider.HOTMAIL
        val hotmailAuth = FixtureAuthorization(SpaceAccount("hotmail-home-id", "fixture@example.invalid"), configured = false)
        val gmail = SpaceMailRepository(File(directory, "gmail"), FixtureAuthorization(), GmailMailbox().api,
            schedule = { SpaceMailSyncJob.schedule(context, gmailProvider, it) }, foregroundIntervalMillis = 250)
        val mailbox = HotmailMailbox()
        val hotmail = SpaceMailRepository(File(directory, "hotmail"), hotmailAuth, mailbox.api,
            schedule = { SpaceMailSyncJob.schedule(context, hotmailProvider, it) }, foregroundIntervalMillis = 250)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        try {
            compose.setContent {
                var managing by remember { mutableStateOf<SpaceMailProvider?>(null) }
                MaterialTheme {
                    Column {
                        SpaceConnectionPanels(spaceId, enabled = true, onManageMail = { managing = it }, onManageDrive = {}, onManageTasks = {},
                            gmailOverride = gmail, hotmailOverride = hotmail,
                            requested = setOf(SpaceNativePanel.GMAIL, SpaceNativePanel.HOTMAIL))
                        managing?.let { provider ->
                            SpaceMailDialog(spaceId, provider, onClose = { managing = null },
                                repositoryOverride = if (provider == gmailProvider) gmail else hotmail)
                        }
                    }
                }
            }
            compose.onNodeWithTag("space-gmail-open").performClick()
            clickEnabled("space-gmail-authorize")
            val gmailMessage = compose.onNodeWithText("Gmailの模擬メール")
            compose.waitUntil(10_000) { gmailMessage.isDisplayed() }
            assertScheduled(job(scheduler, SpaceGmailSyncJob::class.java))

            compose.onNodeWithTag("space-hotmail-open").performClick()
            clickEnabled("space-hotmail-authorize")
            val error = compose.onNodeWithText(context.getString(R.string.space_hotmail_setup_required))
            compose.waitUntil(10_000) { error.isDisplayed() }
            hotmailAuth.configured = true
            clickEnabled("space-hotmail-authorize")
            clickEnabled("space-hotmail-toggle")
            val original = compose.onNodeWithText("Hotmailの最初のメール")
            compose.waitUntil(10_000) { original.isDisplayed() }
            gmailMessage.assertDoesNotExist()
            assertScheduled(job(scheduler, SpaceHotmailSyncJob::class.java))

            mailbox.newMessage = true
            val updated = compose.onNodeWithText("Hotmailの新着メール")
            compose.waitUntil(10_000) { updated.isDisplayed() }
            original.assertDoesNotExist()

            compose.onNodeWithTag("space-hotmail-open").performClick()
            clickEnabled("space-hotmail-disconnect")
            compose.waitUntil(10_000) { gmailMessage.isDisplayed() && job(scheduler, SpaceHotmailSyncJob::class.java) == null }
            updated.assertDoesNotExist()
            assertScheduled(job(scheduler, SpaceGmailSyncJob::class.java))
        } finally {
            runBlocking {
                gmail.disconnect(spaceId)
                hotmail.disconnect(spaceId)
            }
            directory.deleteRecursively()
        }
    }

    private fun job(scheduler: JobScheduler, service: Class<out SpaceMailSyncJob>): JobInfo? = scheduler.allPendingJobs
        .singleOrNull { it.service.className == service.name }

    private fun assertScheduled(scheduled: JobInfo?) {
        assertTrue(scheduled?.isPeriodic == true && scheduled.isPersisted)
        assertEquals(JobInfo.getMinPeriodMillis(), scheduled?.intervalMillis)
    }

    private fun clickEnabled(tag: String) {
        val action = compose.onNode(hasTestTag(tag) and isEnabled())
        compose.waitUntil(10_000) { action.isDisplayed() }
        action.performClick()
    }

    private class FixtureAuthorization(
        private val account: SpaceAccount? = null,
        @Volatile var configured: Boolean = true,
    ) : SpaceAuthorization {
        override suspend fun authorize(activity: Activity): SpaceAccessGrant.Token {
            if (!configured) throw SpaceConnectionFailure(SpaceConnectionIssue.SETUP_REQUIRED)
            return SpaceAccessGrant.Token("fixture-token", account)
        }

        override suspend fun renew(accountId: String, rejectedToken: SpaceAccessGrant.Token?) = SpaceAccessGrant.Token("fixture-token", account)
    }

    private class GmailMailbox {
        val api = GmailApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.pathSegments.last()) {
                "profile" -> """{"emailAddress":"fixture@example.invalid","historyId":"1"}"""
                "messages" -> """{"messages":[{"id":"message"}]}"""
                "message" -> """{"internalDate":"1760000000000","labelIds":["INBOX","UNREAD"],"payload":{"headers":[{"name":"Subject","value":"Gmailの模擬メール"}]}}"""
                else -> error("Unexpected Gmail API path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_2).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build())
    }

    private class HotmailMailbox {
        @Volatile var newMessage = false
        val api = HotmailApi(OkHttpClient.Builder().addInterceptor { chain ->
            val subject = if (newMessage) "Hotmailの新着メール" else "Hotmailの最初のメール"
            val body = """{"value":[{"id":"message","subject":"$subject","receivedDateTime":"2026-12-16T02:10:00Z","isRead":false}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_2).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build())
    }
}
