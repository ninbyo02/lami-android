package io.github.ninbyo02.lami.spaces

import android.app.Activity
import java.time.LocalDate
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
class SpaceTasksTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun readsOnlyDatedUnfinishedTasksAndUsesCalendarDatesWithUtcBounds() = runBlocking {
        val fixture = TasksFixture()
        val listing = fixture.api.listing(TOKEN, "work-list", TODAY)
        assertEquals(listOf("today", "older", "yesterday"), listing.tasks.map(SpaceTask::id))
        assertEquals(TODAY, listing.tasks.first().due)
        assertEquals("Work", listing.list.title)

        val requests = fixture.requests.filter { it.url.encodedPath.endsWith("/tasks") }
        assertEquals(3, requests.size)
        assertTrue(requests.any { it.url.queryParameter("pageToken") == "today-next" })
        for (request in requests) {
            val dueMin = request.url.queryParameter("dueMin")
            assertEquals("tasks.googleapis.com", request.url.host)
            assertEquals("GET", request.method)
            assertEquals("/tasks/v1/lists/work-list/tasks", request.url.encodedPath)
            assertEquals("false", request.url.queryParameter("showCompleted"))
            assertEquals("items(id,title,status,due),nextPageToken", request.url.queryParameter("fields"))
            if (dueMin != null) {
                assertEquals("2026-12-15T23:59:59Z", dueMin)
                assertEquals("2026-12-17T00:00:00Z", request.url.queryParameter("dueMax"))
            } else {
                assertEquals("2026-12-15T23:59:59Z", request.url.queryParameter("dueMax"))
            }
        }
    }

    @Test fun paginatesListsAndRestoresTheSelectedListWithoutStoringAToken() = runBlocking {
        val fixture = TasksFixture()
        val auth = FixtureAuthorization()
        val scheduled = mutableListOf<Boolean>()
        val repo = SpaceTasksRepository(folder.root, auth, fixture.api, schedule = { scheduled += it }, today = { TODAY })
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val session = repo.session(TOKEN)
        val lists = repo.lists(session)
        assertEquals(listOf("work-list"), lists.lists.map(SpaceTaskList::id))
        val more = repo.lists(session, lists.nextPageToken)
        assertEquals(listOf("private-list"), more.lists.map(SpaceTaskList::id))

        repo.connect(first, session, lists.lists.single().id)
        repo.connect(second, session, more.lists.single().id)
        val restored = SpaceTasksRepository(folder.root, auth, fixture.api, schedule = {}, today = { TODAY })
        restored.load()
        assertEquals("Work", restored.observe(first).first().link?.list?.title)
        assertEquals("Personal", restored.observe(second).first().link?.list?.title)
        assertEquals("today", restored.observe(second).first().listing?.tasks?.first()?.id)
        assertFalse(folder.root.resolve("lists.json").readText().contains(TOKEN.value))

        repo.disconnect(first)
        assertTrue(scheduled.last())
        assertNull(repo.observe(first).first().listing)
        repo.disconnect(second)
        assertFalse(scheduled.last())
    }

    @Test fun refreshesOncePerListEvenWhenSeveralSpacesUseItAndTheDateChanges() = runBlocking {
        val fixture = TasksFixture()
        var day = TODAY
        val auth = FixtureAuthorization()
        val repo = SpaceTasksRepository(folder.root, auth, fixture.api, schedule = {}, today = { day })
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val session = repo.session(TOKEN)
        repo.connect(first, session, "work-list")
        repo.connect(second, session, "work-list")
        day = TODAY.plusDays(1)
        fixture.requests.clear()
        repo.refreshConnected()
        assertEquals(listOf("fixture@example.invalid"), auth.accounts)
        assertEquals(1, fixture.requests.count { it.url.encodedPath == "/tasks/v1/users/@me/lists/work-list" })
        assertEquals(day, repo.observe(first).first().listing?.day)
        assertEquals(repo.observe(first).first().listing, repo.observe(second).first().listing)
    }

    @Test fun checksTheAccountBeforeRequestingTasksAndHidesRemovedLists() = runBlocking {
        val fixture = TasksFixture()
        val repo = SpaceTasksRepository(folder.root, FixtureAuthorization(), fixture.api, schedule = {}, today = { TODAY })
        val space = UUID.randomUUID().toString()
        repo.connect(space, repo.session(TOKEN), "work-list")
        fixture.requests.clear()
        fixture.accountId = "other-user"
        repo.refresh(space, force = true)
        assertEquals(listOf("openidconnect.googleapis.com"), fixture.requests.map { it.url.host })
        assertEquals(SpaceConnectionIssue.SIGN_IN_REQUIRED, repo.observe(space).first().issue)
        assertNull(repo.observe(space).first().listing)

        fixture.accountId = "tasks-user"
        repo.connect(space, repo.session(TOKEN), "work-list")
        fixture.listAvailable = false
        repo.refresh(space, force = true)
        assertEquals(SpaceConnectionIssue.RESOURCE_UNAVAILABLE, repo.observe(space).first().issue)
        assertNull(repo.observe(space).first().listing)
    }

    private class FixtureAuthorization : SpaceAuthorization {
        val accounts = mutableListOf<String>()
        override suspend fun authorize(activity: Activity) = TOKEN
        override suspend fun renew(accountId: String, rejectedToken: SpaceAccessGrant.Token?): SpaceAccessGrant.Token {
            accounts += accountId
            return TOKEN
        }
    }

    private class TasksFixture {
        @Volatile var accountId = "tasks-user"
        @Volatile var listAvailable = true
        val requests = CopyOnWriteArrayList<Request>()
        val api = GoogleTasksApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request().also { requests += it }
            val path = request.url.encodedPath
            val exists = path != "/tasks/v1/users/@me/lists/work-list" || listAvailable
            val json = when (path) {
                "/v1/userinfo" -> JSONObject().put("sub", accountId).put("email", "fixture@example.invalid").put("email_verified", true)
                "/tasks/v1/users/@me/lists" -> if (request.url.queryParameter("pageToken") == null) {
                    JSONObject().put("items", JSONArray().put(list("work-list", "Work"))).put("nextPageToken", "more-lists")
                } else {
                    JSONObject().put("items", JSONArray().put(list("private-list", "Personal")))
                }
                "/tasks/v1/users/@me/lists/work-list" -> list("work-list", "Work")
                "/tasks/v1/users/@me/lists/private-list" -> list("private-list", "Personal")
                "/tasks/v1/lists/work-list/tasks", "/tasks/v1/lists/private-list/tasks" -> tasks(request)
                else -> error("Unexpected Tasks request $path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_2).code(if (exists) 200 else 404)
                .message("fixture").body(json.toString().toResponseBody("application/json".toMediaType())).build()
        }.build())

        private fun tasks(request: Request): JSONObject {
            val items = JSONArray()
            val json = JSONObject().put("items", items)
            if (request.url.queryParameter("dueMin") == null) {
                items.put(task("yesterday", TODAY.minusDays(1)))
                    .put(task("older", TODAY.minusDays(4)))
                    .put(task("undated", null))
            } else if (request.url.queryParameter("pageToken") == null) {
                items.put(task("future", TODAY.plusDays(2))).put(task("completed", TODAY, "completed"))
                json.put("nextPageToken", "today-next")
            } else {
                items.put(task("today", TODAY))
            }
            return json
        }

        private fun list(id: String, title: String) = JSONObject().put("id", id).put("title", title)

        private fun task(id: String, due: LocalDate?, status: String = "needsAction") =
            JSONObject().put("id", id).put("title", id).put("due", due?.let { "${it}T00:00:00.000Z" }).put("status", status)
    }

    companion object {
        private val TODAY = LocalDate.of(2026, 12, 16)
        private val TOKEN = SpaceAccessGrant.Token("isolated-tasks-fixture")
    }
}
