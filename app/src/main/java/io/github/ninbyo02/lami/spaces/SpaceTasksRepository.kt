package io.github.ninbyo02.lami.spaces

import android.content.Context
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class SpaceTasksLink(val account: SpaceAccount, val list: SpaceTaskList)

internal data class SpaceTasksState(
    val link: SpaceTasksLink? = null,
    val listing: SpaceTasksListing? = null,
    val refreshing: Boolean = false,
    val issue: SpaceConnectionIssue? = null,
)

internal class SpaceTasksRepository(
    directory: File,
    val authorization: SpaceAuthorization,
    private val api: GoogleTasksApi,
    private val schedule: (Boolean) -> Unit,
    val foregroundIntervalMillis: Long = 60_000,
    private val today: () -> LocalDate = { LocalDate.now() },
) {
    private val disk = SpaceTasksDisk(directory)
    private val access = SpaceGoogleAccess(authorization, api::account)
    private val lock = Mutex()
    private val saved = MutableStateFlow<Map<String, SavedSpaceTasks>?>(null)
    private val statuses = MutableStateFlow<Map<String, Status>>(emptyMap())

    private data class Status(val refreshing: Boolean = false, val issue: SpaceConnectionIssue? = null)

    fun observe(spaceId: String) = combine(saved, statuses) { records, updates ->
        val record = records?.get(spaceId)
        val status = updates[spaceId]
        SpaceTasksState(
            link = record?.link,
            listing = record?.listing?.takeUnless { status?.issue?.requiresReconnect() == true },
            refreshing = status?.refreshing == true,
            issue = status?.issue,
        )
    }.distinctUntilChanged()

    suspend fun load() {
        lock.withLock { schedule(current().isNotEmpty()) }
    }

    suspend fun session(token: SpaceAccessGrant.Token) = access.session(token)

    suspend fun session(account: SpaceAccount) = access.renew(account)

    suspend fun lists(session: SpaceGoogleSession, pageToken: String? = null) =
        access.read(session) { api.lists(it, pageToken) }

    suspend fun connect(spaceId: String, session: SpaceGoogleSession, listId: String) {
        require(isSpaceId(spaceId))
        lock.withLock {
            val listing = access.read(session) { api.listing(it, listId, today()) }
            val record = SavedSpaceTasks(SpaceTasksLink(session.account, listing.list), listing)
            val records = current().updateList(record) + (spaceId to record)
            commit(records, reschedule = true)
            report(records.spacesFor(record.link), Status())
        }
    }

    suspend fun disconnect(spaceId: String) = lock.withLock {
        val records = current()
        if (spaceId in records) {
            commit(records - spaceId, reschedule = true)
            statuses.update { it - spaceId }
        }
    }

    suspend fun refreshConnected() {
        val spaces = lock.withLock { current().entries.distinctBy { it.value.link.key }.map { it.key } }
        spaces.forEach { refresh(it) }
    }

    suspend fun refresh(spaceId: String, force: Boolean = false) = lock.withLock {
        val records = current()
        val record = records[spaceId] ?: return@withLock
        val day = today()
        val old = record.listing
        val age = System.currentTimeMillis() - (old?.checkedAt ?: 0L)
        if (!force && old?.day == day && age in 0 until foregroundIntervalMillis / 2) return@withLock

        val linkedSpaces = records.spacesFor(record.link)
        report(linkedSpaces, Status(refreshing = true, issue = statuses.value[spaceId]?.issue))
        try {
            val session = access.renew(record.link.account)
            val listing = access.read(session) { api.listing(it, record.link.list.id, day) }
            commit(records.updateList(SavedSpaceTasks(SpaceTasksLink(session.account, listing.list), listing)))
            report(linkedSpaces, Status())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val issue = (failure as? SpaceConnectionFailure)?.issue ?: SpaceConnectionIssue.UNAVAILABLE
            report(linkedSpaces, Status(issue = issue))
            if (issue.requiresReconnect() && old != null) {
                try {
                    commit(records.updateList(record.copy(listing = null)))
                } catch (_: SpaceConnectionFailure) {
                    // Keep the cached tasks hidden when the storage cannot be written.
                }
            }
        } finally {
            val status = statuses.value[spaceId]
            if (status?.refreshing == true) report(linkedSpaces, status.copy(refreshing = false))
        }
    }

    private fun report(spaces: Set<String>, status: Status) {
        statuses.update { it + spaces.associateWith { status } }
    }

    private suspend fun current() = saved.value ?: withContext(Dispatchers.IO) { disk.read() }
        .also { saved.value = it }

    private suspend fun commit(records: Map<String, SavedSpaceTasks>, reschedule: Boolean = false) = withContext(Dispatchers.IO) {
        disk.write(records)
        saved.value = records
        if (reschedule) schedule(records.isNotEmpty())
    }

    companion object {
        @Volatile private var shared: SpaceTasksRepository? = null

        fun get(context: Context): SpaceTasksRepository = shared ?: synchronized(this) {
            shared ?: context.applicationContext.let { app ->
                SpaceTasksRepository(
                    app.noBackupFilesDir.resolve("space-tasks"),
                    GoogleSpaceAuthorization(app, SPACE_TASKS_SCOPE, "openid", GOOGLE_EMAIL_SCOPE),
                    GoogleTasksApi(),
                    schedule = { SpaceTasksSyncJob.schedule(app, it) },
                ).also { shared = it }
            }
        }
    }
}

private val SpaceTasksLink.key get() = account.id to list.id

private fun Map<String, SavedSpaceTasks>.spacesFor(link: SpaceTasksLink) = filterValues { it.link.key == link.key }.keys

private fun Map<String, SavedSpaceTasks>.updateList(record: SavedSpaceTasks) =
    mapValues { (_, existing) -> if (existing.link.key == record.link.key) record else existing }

private fun SpaceConnectionIssue.requiresReconnect() =
    this == SpaceConnectionIssue.SIGN_IN_REQUIRED || this == SpaceConnectionIssue.RESOURCE_UNAVAILABLE

private data class SavedSpaceTasks(val link: SpaceTasksLink, val listing: SpaceTasksListing?)

private class SpaceTasksDisk(directory: File) {
    private val file = SpaceConnectionFile(directory.resolve("lists.json"))

    fun read(): Map<String, SavedSpaceTasks> {
        val json = file.read() ?: return emptyMap()
        return try {
            json.keys().asSequence().associateWith { spaceId ->
                val record = json.getJSONObject(spaceId)
                val account = SpaceAccount(record.getString("accountId"), record.getString("email"))
                val list = SpaceTaskList(record.getString("listId"), record.getString("listTitle"))
                val listing = record.optJSONArray("tasks")?.let { tasks ->
                    val entries = List(tasks.length()) { index ->
                        val task = tasks.getJSONObject(index)
                        SpaceTask(task.getString("id"), task.getString("title"), LocalDate.parse(task.getString("due")))
                    }
                    SpaceTasksListing(list, entries, LocalDate.parse(record.getString("day")), record.getLong("checkedAt"))
                }
                SavedSpaceTasks(SpaceTasksLink(account, list), listing)
            }
        } catch (_: Exception) {
            throw SpaceConnectionFailure(SpaceConnectionIssue.STORAGE)
        }
    }

    fun write(records: Map<String, SavedSpaceTasks>) {
        val json = JSONObject()
        records.forEach { (spaceId, record) ->
            val (account, list) = record.link
            val item = JSONObject().put("accountId", account.id).put("email", account.label)
                .put("listId", list.id).put("listTitle", list.title)
            record.listing?.let { listing ->
                val tasks = JSONArray(listing.tasks.map {
                    JSONObject().put("id", it.id).put("title", it.title).put("due", it.due.toString())
                })
                item.put("day", listing.day.toString()).put("checkedAt", listing.checkedAt).put("tasks", tasks)
            }
            json.put(spaceId, item)
        }
        file.write(json)
    }
}
