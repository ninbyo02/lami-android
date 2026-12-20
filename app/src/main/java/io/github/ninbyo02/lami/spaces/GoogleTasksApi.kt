package io.github.ninbyo02.lami.spaces

import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject

internal const val SPACE_TASKS_DAILY_LIMIT = 15

internal data class SpaceTaskList(val id: String, val title: String)

internal data class SpaceTasksLists(val lists: List<SpaceTaskList>, val nextPageToken: String?)

internal data class SpaceTask(val id: String, val title: String, val due: LocalDate)

internal data class SpaceTasksListing(
    val list: SpaceTaskList,
    val tasks: List<SpaceTask>,
    val day: LocalDate,
    val checkedAt: Long,
)

internal class GoogleTasksApi(client: OkHttpClient = SpaceDataHttp.client) {
    private val http = SpaceDataHttp(client, SpaceConnectionIssue.SETUP_REQUIRED)

    suspend fun account(token: SpaceAccessGrant.Token): SpaceAccount {
        val url = "https://openidconnect.googleapis.com/v1/userinfo".toHttpUrl()
        val user = requireNotNull(http.get(url, token.value))
        val id = user.optString("sub")
        val email = user.optString("email").trim().lowercase(Locale.ROOT)
        if (id.isBlank() || email.isBlank() || !user.optBoolean("email_verified")) {
            throw SpaceConnectionFailure(SpaceConnectionIssue.SIGN_IN_REQUIRED)
        }
        return SpaceAccount(id, email)
    }

    suspend fun lists(token: SpaceAccessGrant.Token, pageToken: String?): SpaceTasksLists {
        val url = listsEndpoint.newBuilder()
            .addQueryParameter("maxResults", "50")
            .addQueryParameter("fields", "items(id,title),nextPageToken")
            .apply { pageToken?.let { addQueryParameter("pageToken", it) } }
            .build()
        val page = page(url, token)
        return SpaceTasksLists(page.items.map(JSONObject::taskList).distinctBy(SpaceTaskList::id), page.next)
    }

    suspend fun listing(token: SpaceAccessGrant.Token, listId: String, today: LocalDate): SpaceTasksListing = coroutineScope {
        if (listId.isBlank() || listId == "." || listId == "..") {
            throw SpaceConnectionFailure(SpaceConnectionIssue.RESOURCE_UNAVAILABLE)
        }
        val listUrl = listsEndpoint.newBuilder().addPathSegment(listId)
            .addQueryParameter("fields", "id,title").build()
        val list = http.get(listUrl, token.value, allowMissing = true)?.taskList()
            ?: throw SpaceConnectionFailure(SpaceConnectionIssue.RESOURCE_UNAVAILABLE)

        val todayTasks = async { tasksDue(token, list.id, day = today, overdue = false) }
        val overdueTasks = async { tasksDue(token, list.id, day = today, overdue = true) }
        val tasks = (todayTasks.await() + overdueTasks.await().sortedBy(SpaceTask::due)).distinctBy(SpaceTask::id)
        SpaceTasksListing(list, tasks, today, System.currentTimeMillis())
    }

    private suspend fun tasksDue(token: SpaceAccessGrant.Token, listId: String, day: LocalDate, overdue: Boolean): List<SpaceTask> {
        // Google Tasks' due field is a date, even though its wire format is an RFC 3339 timestamp.
        val startOfDay = day.atStartOfDay().toInstant(ZoneOffset.UTC)
        val end = if (overdue) startOfDay.minusSeconds(1) else day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        val url = service.newBuilder().addPathSegment("lists").addPathSegment(listId).addPathSegment("tasks")
            .addQueryParameter("showCompleted", "false")
            .addQueryParameter("showDeleted", "false")
            .addQueryParameter("showHidden", "false")
            .addQueryParameter("showAssigned", "true")
            .addQueryParameter("dueMax", end.toString())
            .apply { if (!overdue) addQueryParameter("dueMin", startOfDay.minusSeconds(1).toString()) }
            .addQueryParameter("maxResults", "50")
            .addQueryParameter("fields", "items(id,title,status,due),nextPageToken")
            .build()
        val result = LinkedHashMap<String, SpaceTask>()
        val seen = mutableSetOf<String>()
        var next: String? = null
        do {
            val pageUrl = if (next == null) url else url.newBuilder().addQueryParameter("pageToken", next).build()
            val page = page(pageUrl, token)
            for (item in page.items) {
                val task = item.pendingTask() ?: continue
                val matches = if (overdue) task.due < day else task.due == day
                if (matches) result.putIfAbsent(task.id, task)
            }
            next = page.next
            if (next != null && result.size < SPACE_TASKS_DAILY_LIMIT && (!seen.add(next) || seen.size == 12)) {
                throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
            }
        } while (next != null && result.size < SPACE_TASKS_DAILY_LIMIT)
        return result.values.take(SPACE_TASKS_DAILY_LIMIT)
    }

    private suspend fun page(url: HttpUrl, token: SpaceAccessGrant.Token): Page {
        val json = requireNotNull(http.get(url, token.value))
        val items = json.optJSONArray("items")?.let { array -> List(array.length()) { array.getJSONObject(it) } }.orEmpty()
        return Page(items, json.optString("nextPageToken").takeIf(String::isNotBlank))
    }

    private data class Page(val items: List<JSONObject>, val next: String?)

    companion object {
        private val service = "https://tasks.googleapis.com/tasks/v1/".toHttpUrl()
        private val listsEndpoint = "https://tasks.googleapis.com/tasks/v1/users/@me/lists".toHttpUrl()
    }
}

private fun JSONObject.taskList() = SpaceTaskList(getString("id"), displayMailText(getString("title")))

private fun JSONObject.pendingTask(): SpaceTask? {
    if (optString("status") != "needsAction") return null
    val date = try {
        LocalDate.parse(optString("due").take(10))
    } catch (_: DateTimeParseException) {
        return null
    }
    return SpaceTask(getString("id"), displayMailText(getString("title")), date)
}
