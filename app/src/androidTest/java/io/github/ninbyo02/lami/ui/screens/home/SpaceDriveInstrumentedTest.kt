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
import io.github.ninbyo02.lami.spaces.GoogleDriveApi
import io.github.ninbyo02.lami.spaces.SpaceAccessGrant
import io.github.ninbyo02.lami.spaces.SpaceAuthorization
import io.github.ninbyo02.lami.spaces.SpaceConnectionFailure
import io.github.ninbyo02.lami.spaces.SpaceConnectionIssue
import io.github.ninbyo02.lami.spaces.SpaceNativePanel
import io.github.ninbyo02.lami.spaces.SpaceDriveRepository
import io.github.ninbyo02.lami.spaces.SpaceDriveSyncJob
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
class SpaceDriveInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun selectsAFolderUpdatesItsFilesAndStopsSyncWhenDisconnected() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("driveSandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "space-drive-fixture-").toFile()
        val spaceId = UUID.randomUUID().toString()
        val auth = FixtureAuthorization()
        val fixture = DriveFixture()
        val repo = SpaceDriveRepository(directory, auth, fixture.api, schedule = { SpaceDriveSyncJob.schedule(context, it) },
            foregroundIntervalMillis = 350)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        try {
            compose.setContent {
                var managing by remember { mutableStateOf(false) }
                MaterialTheme {
                    Column {
                        SpaceConnectionPanels(spaceId, enabled = true, onManageMail = {}, onManageDrive = { managing = true }, onManageTasks = {},
                            driveOverride = repo, requested = setOf(SpaceNativePanel.DRIVE))
                        if (managing) SpaceDriveDialog(spaceId, onClose = { managing = false }, repositoryOverride = repo)
                    }
                }
            }
            click("space-drive-open")
            click("space-drive-authorize")
            val setup = compose.onNodeWithText(context.getString(R.string.space_drive_setup_required))
            compose.waitUntil(10_000) { setup.isDisplayed() }

            auth.configured = true
            click("space-drive-authorize")
            click("space-drive-folder-project-folder")
            click("space-drive-select")
            val original = compose.onNodeWithText("元のファイル")
            compose.waitUntil(10_000) { original.isDisplayed() && driveJob(scheduler) != null }
            val job = driveJob(scheduler)
            assertTrue(job?.isPeriodic == true && job.isPersisted)
            assertEquals(JobInfo.getMinPeriodMillis(), job?.intervalMillis)

            fixture.updated = true
            val recent = compose.onNodeWithText("更新されたファイル")
            compose.waitUntil(10_000) { recent.isDisplayed() }
            original.assertDoesNotExist()

            click("space-drive-open")
            click("space-drive-disconnect")
            compose.waitUntil(10_000) { !recent.isDisplayed() && driveJob(scheduler) == null }
        } finally {
            runBlocking { repo.disconnect(spaceId) }
            directory.deleteRecursively()
        }
    }

    private fun driveJob(scheduler: JobScheduler) = scheduler.allPendingJobs
        .singleOrNull { it.service.className == SpaceDriveSyncJob::class.java.name }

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

    private class DriveFixture {
        @Volatile var updated = false
        val api = GoogleDriveApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val name = if (updated) "更新されたファイル" else "元のファイル"
            val body = when (request.url.encodedPath) {
                "/drive/v3/about" -> """{"user":{"permissionId":"drive-user","emailAddress":"fixture@example.invalid"}}"""
                "/drive/v3/files/root" -> folder("root-id", "マイドライブ")
                "/drive/v3/files/project-folder" -> folder("project-folder", "プロジェクト資料")
                "/drive/v3/files" -> {
                    val query = requireNotNull(request.url.queryParameter("q"))
                    when {
                        query.startsWith("'root-id'") -> """{"files":[${folder("project-folder", "プロジェクト資料")}]}"""
                        "mimeType =" in query -> """{"files":[]}"""
                        else -> """{"files":[{"id":"document","name":"$name","mimeType":"application/vnd.google-apps.document","modifiedTime":"2026-12-16T02:00:00Z"}]}"""
                    }
                }
                else -> error("Unexpected Drive API path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_2).code(200).message("fixture")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build())

        private fun folder(id: String, name: String) =
            """{"id":"$id","name":"$name","mimeType":"application/vnd.google-apps.folder","trashed":false}"""
    }
}
