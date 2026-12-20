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
import io.github.ninbyo02.lami.spaces.GoogleTasksApi
import io.github.ninbyo02.lami.spaces.SpaceAccessGrant
import io.github.ninbyo02.lami.spaces.SpaceAuthorization
import io.github.ninbyo02.lami.spaces.SpaceConnectionFailure
import io.github.ninbyo02.lami.spaces.SpaceConnectionIssue
import io.github.ninbyo02.lami.spaces.SpaceNativePanel
import io.github.ninbyo02.lami.spaces.SpaceTasksRepository
import io.github.ninbyo02.lami.spaces.SpaceTasksSyncJob
import java.nio.file.Files
import java.time.LocalDate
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
class SpaceTasksInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun selectsAListAndRefreshesTodayAndEarlierTasks() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("tasksSandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val localDate = LocalDate.now()
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "space-tasks-fixture-").toFile()
        val spaceId = UUID.randomUUID().toString()
        val authorization = FixtureAuthorization()
        val fixture = TasksFixture(localDate)
        val repo = SpaceTasksRepository(directory, authorization, fixture.api,
            schedule = { SpaceTasksSyncJob.schedule(context, it) }, foregroundIntervalMillis = 350, today = { localDate })
        val scheduler = context.getSystemService(JobScheduler::class.java)
        try {
            compose.setContent {
                var managing by remember { mutableStateOf(false) }
                MaterialTheme {
                    Column {
                        SpaceConnectionPanels(
                            spaceId, enabled = true, onManageMail = {}, onManageDrive = {},
                            onManageTasks = { managing = true }, tasksOverride = repo,
                            requested = setOf(SpaceNativePanel.TASKS),
                        )
                        if (managing) SpaceTasksDialog(spaceId, onClose = { managing = false }, repositoryOverride = repo)
                    }
                }
            }
            click("space-tasks-open")
            click("space-tasks-authorize")
            val setup = compose.onNodeWithText(context.getString(R.string.space_tasks_setup_required))
            compose.waitUntil(10_000) { setup.isDisplayed() }
            authorization.configured = true
            click("space-tasks-authorize")
            click("space-tasks-list-projects")

            val original = compose.onNodeWithText("今日のタスク")
            val earlier = compose.onNodeWithText("先週のタスク")
            compose.waitUntil(10_000) { original.isDisplayed() && earlier.isDisplayed() && job(scheduler) != null }
            val scheduled = job(scheduler)
            assertTrue(scheduled?.isPeriodic == true && scheduled.isPersisted)
            assertEquals(JobInfo.getMinPeriodMillis(), scheduled?.intervalMillis)

            fixture.updated = true
            val updated = compose.onNodeWithText("更新されたタスク")
            compose.waitUntil(10_000) { updated.isDisplayed() && earlier.isDisplayed() }
            original.assertDoesNotExist()

            click("space-tasks-open")
            click("space-tasks-disconnect")
            compose.waitUntil(10_000) { !updated.isDisplayed() && job(scheduler) == null }
        } finally {
            runBlocking { repo.disconnect(spaceId) }
            directory.deleteRecursively()
        }
    }

    private fun job(scheduler: JobScheduler) = scheduler.allPendingJobs
        .singleOrNull { it.service.className == SpaceTasksSyncJob::class.java.name }

    private fun click(tag: String) {
        val button = compose.onNode(hasTestTag(tag) and isEnabled())
        compose.waitUntil(10_000) { button.isDisplayed() }
        compose.onNodeWithTag(tag).performClick()
    }

    private class FixtureAuthorization : SpaceAuthorization {
        @Volatile var configured = false

        override suspend fun authorize(activity: Activity): SpaceAccessGrant.Token {
            if (!configured) throw SpaceConnectionFailure(SpaceConnectionIssue.SETUP_REQUIRED)
            return SpaceAccessGrant.Token("fixture-token")
        }

        override suspend fun renew(accountId: String, rejectedToken: SpaceAccessGrant.Token?) =
            SpaceAccessGrant.Token("fixture-token")
    }

    private class TasksFixture(private val today: LocalDate) {
        @Volatile var updated = false
        val api = GoogleTasksApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val name = if (updated) "更新されたタスク" else "今日のタスク"
            val json = when (request.url.encodedPath) {
                "/v1/userinfo" -> """{"sub":"test-tasks-account","email":"fixture@example.invalid","email_verified":true}"""
                "/tasks/v1/users/@me/lists" -> """{"items":[{"id":"projects","title":"プロジェクト"}]}"""
                "/tasks/v1/users/@me/lists/projects" -> """{"id":"projects","title":"プロジェクト"}"""
                "/tasks/v1/lists/projects/tasks" -> {
                    if (request.url.queryParameter("dueMin") == null) {
                        task("past", "先週のタスク", today.minusDays(6))
                    } else task("current", name, today)
                }
                else -> error("Unexpected Tasks API request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_2).code(200).message("fixture")
                .body(json.toResponseBody("application/json".toMediaType())).build()
        }.build())

        private fun task(id: String, title: String, date: LocalDate) =
            """{"items":[{"id":"$id","title":"$title","status":"needsAction","due":"${date}T00:00:00Z"}]}"""
    }
}
