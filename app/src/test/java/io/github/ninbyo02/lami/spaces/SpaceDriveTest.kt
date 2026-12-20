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
import org.junit.Assert.assertFalse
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
class SpaceDriveTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun listsDirectFilesByModificationTimeAndFollowsPages() = runBlocking {
        val fixture = DriveFixture().apply { projectDriveId = "team-drive" }
        val ref = SpaceDriveFolderRef("project-folder", "resource-key")
        val listing = fixture.api.listing(TOKEN, ref)
        assertEquals("Project folder", listing.folder.name)
        assertEquals(listOf("latest", "older"), listing.files.map(SpaceDriveFile::id))
        assertEquals(Instant.parse("2026-12-16T08:02:30Z").toEpochMilli(), listing.files.first().modifiedAt)
        assertEquals("https://drive.google.com/open?id=latest", listing.files.first().openUrl)
        assertEquals("https://docs.google.com/document/d/older/edit", listing.files.last().openUrl)

        val queries = fixture.requests.filter { it.url.encodedPath == "/drive/v3/files" }
        assertEquals(listOf(null, "rest-of-files"), queries.map { it.url.queryParameter("pageToken") })
        for (request in queries) {
            assertEquals("GET", request.method)
            assertEquals("www.googleapis.com", request.url.host)
            assertEquals("'project-folder' in parents and trashed = false and mimeType != 'application/vnd.google-apps.folder'",
                request.url.queryParameter("q"))
            assertEquals("modifiedTime desc", request.url.queryParameter("orderBy"))
            assertEquals("project-folder/resource-key", request.header("X-Goog-Drive-Resource-Keys"))
            assertEquals("drive", request.url.queryParameter("corpora"))
            assertEquals("team-drive", request.url.queryParameter("driveId"))
            assertEquals("nextPageToken,incompleteSearch,files(id,name,mimeType,modifiedTime,webViewLink,resourceKey)",
                request.url.queryParameter("fields"))
            assertNull(request.url.queryParameter("alt"))
        }
    }

    @Test fun selectsFoldersFromTheTreeAndFromDriveLinks() = runBlocking {
        val fixture = DriveFixture()
        val root = fixture.api.folder(TOKEN, SpaceDriveFolderRef("root"))
        val first = fixture.api.folders(TOKEN, root.ref, pageToken = null)
        val second = fixture.api.folders(TOKEN, root.ref, pageToken = first.nextPageToken)
        assertEquals(listOf("project-folder", "other-folder"), (first.folders + second.folders).map { it.ref.id })
        assertEquals(
            SpaceDriveFolderRef("project-folder", "my-key"),
            driveFolderRef("https://drive.google.com/drive/u/0/folders/project-folder?resourcekey=my-key"),
        )
        assertEquals(SpaceDriveFolderRef("project-folder"), driveFolderRef("https://drive.google.com/open?id=project-folder"))
        assertNull(driveFolderRef("https://drive.google.com.example.invalid/drive/folders/project-folder"))
        assertNull(driveFolderRef("https://drive.google.com/drive/folders/project-folder?resourcekey=a%0D%0Ab"))
    }

    @Test fun restoresIndependentFoldersAndUpdatesOnlyLinkedFolders() = runBlocking {
        val fixture = DriveFixture()
        val auth = FixtureAuthorization()
        val scheduled = mutableListOf<Boolean>()
        val repo = SpaceDriveRepository(folder.root, auth, fixture.api, schedule = { scheduled += it }, foregroundIntervalMillis = 1)
        val projectSpace = UUID.randomUUID().toString()
        val otherSpace = UUID.randomUUID().toString()
        val session = repo.session(TOKEN)
        repo.connect(projectSpace, session, SpaceDriveFolderRef("project-folder"))
        repo.connect(otherSpace, session, SpaceDriveFolderRef("other-folder"))

        val reloaded = SpaceDriveRepository(folder.root, auth, fixture.api, schedule = {}, foregroundIntervalMillis = 1)
        reloaded.load()
        assertEquals("project-folder", reloaded.observe(projectSpace).first().link?.folder?.ref?.id)
        assertEquals("Other file", reloaded.observe(otherSpace).first().listing?.files?.single()?.name)
        assertFalse(folder.root.resolve("folders.json").readText().contains(TOKEN.value))

        fixture.latestName = "Updated project"
        repo.refreshConnected()
        assertEquals("Updated project", repo.observe(projectSpace).first().listing?.files?.first()?.name)
        assertEquals(listOf("fixture@example.invalid", "fixture@example.invalid"), auth.requestedAccounts)
        repo.disconnect(projectSpace)
        assertNull(repo.observe(projectSpace).first().link)
        assertTrue(scheduled.last())
        repo.disconnect(otherSpace)
        assertFalse(scheduled.last())
    }

    @Test fun keepsFileMetadataHiddenWhenTheAccountOrFolderIsNoLongerAuthorized() = runBlocking {
        val fixture = DriveFixture()
        val repo = SpaceDriveRepository(folder.root, FixtureAuthorization(), fixture.api, schedule = {})
        val space = UUID.randomUUID().toString()
        val ref = SpaceDriveFolderRef("project-folder")
        repo.connect(space, repo.session(TOKEN), ref)
        fixture.requests.clear()
        fixture.accountId = "different-drive-user"
        repo.refresh(space, force = true)
        assertEquals(listOf("/drive/v3/about"), fixture.requests.map { it.url.encodedPath })
        assertNull(repo.observe(space).first().listing)
        assertEquals(SpaceConnectionIssue.SIGN_IN_REQUIRED, repo.observe(space).first().issue)

        fixture.accountId = "drive-user"
        repo.connect(space, repo.session(TOKEN), ref)
        fixture.folderAvailable = false
        repo.refresh(space, force = true)
        assertNull(repo.observe(space).first().listing)
        assertEquals(SpaceConnectionIssue.RESOURCE_UNAVAILABLE, repo.observe(space).first().issue)
    }

    private class FixtureAuthorization : SpaceAuthorization {
        val requestedAccounts = mutableListOf<String>()
        override suspend fun authorize(activity: Activity) = TOKEN
        override suspend fun renew(accountId: String, rejectedToken: SpaceAccessGrant.Token?): SpaceAccessGrant.Token {
            requestedAccounts += accountId
            return TOKEN
        }
    }

    private class DriveFixture {
        @Volatile var latestName = "New file"
        @Volatile var accountId = "drive-user"
        @Volatile var folderAvailable = true
        @Volatile var projectDriveId: String? = null
        val requests = CopyOnWriteArrayList<Request>()

        val api = GoogleDriveApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request().also { requests += it }
            val path = request.url.encodedPath
            val exists = path != "/drive/v3/files/project-folder" || folderAvailable
            val body = when (path) {
                "/drive/v3/about" -> JSONObject().put("user", JSONObject().put("permissionId", accountId)
                    .put("emailAddress", "fixture@example.invalid"))
                "/drive/v3/files/root" -> folder("drive-root", "My Drive")
                "/drive/v3/files/project-folder" -> folder("project-folder", "Project folder").put("driveId", projectDriveId)
                "/drive/v3/files/other-folder" -> folder("other-folder", "Other folder")
                "/drive/v3/files" -> list(request)
                else -> error("Unexpected Drive path $path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_2).code(if (exists) 200 else 404).message("fixture")
                .body(body.toString().toResponseBody("application/json".toMediaType())).build()
        }.build())

        private fun list(request: Request): JSONObject {
            val query = request.url.queryParameter("q").orEmpty()
            val page = request.url.queryParameter("pageToken")
            val response = JSONObject()
            val entry = when {
                query.startsWith("'drive-root'") && page == null -> {
                    response.put("nextPageToken", "rest-of-folders")
                    folder("project-folder", "Project folder")
                }
                query.startsWith("'drive-root'") -> folder("other-folder", "Other folder")
                query.startsWith("'project-folder'") && page == null -> {
                    response.put("nextPageToken", "rest-of-files")
                    file("older", "Old file", "2026-12-15T08:02:30Z", "https://docs.google.com/document/d/older/edit")
                }
                query.startsWith("'project-folder'") -> file("latest", latestName, "2026-12-16T08:02:30Z", "https://other.example.invalid/file")
                query.startsWith("'other-folder'") -> file("other", "Other file", "2026-12-14T08:02:30Z", "https://drive.google.com/open?id=other")
                else -> error("Unexpected folder query $query")
            }
            return response.put("files", JSONArray().put(entry))
        }

        private fun folder(id: String, name: String) = JSONObject().put("id", id).put("name", name)
            .put("mimeType", "application/vnd.google-apps.folder").put("trashed", false)

        private fun file(id: String, name: String, modified: String, url: String) = JSONObject().put("id", id).put("name", name)
            .put("mimeType", "application/vnd.google-apps.document").put("modifiedTime", modified).put("webViewLink", url)
    }

    companion object {
        private val TOKEN = SpaceAccessGrant.Token("temporary-fixture-token")
    }
}
