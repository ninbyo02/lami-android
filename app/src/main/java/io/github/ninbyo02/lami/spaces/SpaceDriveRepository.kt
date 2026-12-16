package io.github.ninbyo02.lami.spaces

import android.content.Context
import java.io.File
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

internal data class SpaceDriveLink(val account: SpaceAccount, val folder: SpaceDriveFolder)

internal data class SpaceDriveState(
    val link: SpaceDriveLink? = null,
    val listing: SpaceDriveListing? = null,
    val refreshing: Boolean = false,
    val issue: SpaceConnectionIssue? = null,
)

internal class SpaceDriveRepository(
    directory: File,
    val authorization: SpaceAuthorization,
    private val api: GoogleDriveApi,
    private val schedule: (Boolean) -> Unit,
    val foregroundIntervalMillis: Long = 60_000,
) {
    private val disk = SpaceDriveDisk(directory)
    private val access = SpaceGoogleAccess(authorization, api::account)
    private val lock = Mutex()
    private val saved = MutableStateFlow<Map<String, SavedSpaceDrive>?>(null)
    private val statuses = MutableStateFlow<Map<String, Status>>(emptyMap())

    private data class Status(val refreshing: Boolean = false, val issue: SpaceConnectionIssue? = null)

    fun observe(spaceId: String) = combine(saved, statuses) { records, statuses ->
        val item = records?.get(spaceId)
        val status = statuses[spaceId]
        SpaceDriveState(
            link = item?.link,
            listing = item?.listing?.takeUnless { status?.issue?.requiresNewConnection() == true },
            refreshing = status?.refreshing == true,
            issue = status?.issue,
        )
    }.distinctUntilChanged()

    suspend fun load() {
        lock.withLock { schedule(current().isNotEmpty()) }
    }

    suspend fun session(token: SpaceAccessGrant.Token) = access.session(token)

    suspend fun session(account: SpaceAccount) = access.renew(account)

    suspend fun root(session: SpaceGoogleSession): SpaceDriveFolder = folder(session, SpaceDriveFolderRef("root"))

    suspend fun folder(session: SpaceGoogleSession, ref: SpaceDriveFolderRef): SpaceDriveFolder =
        access.read(session) { api.folder(it, ref) }

    suspend fun folders(session: SpaceGoogleSession, parent: SpaceDriveFolderRef, pageToken: String? = null): SpaceDriveFolders =
        access.read(session) { api.folders(it, parent, pageToken) }

    suspend fun connect(spaceId: String, session: SpaceGoogleSession, folder: SpaceDriveFolderRef) {
        require(isSpaceId(spaceId))
        lock.withLock {
            val listing = access.read(session) { api.listing(it, folder) }
            val record = SavedSpaceDrive(SpaceDriveLink(session.account, listing.folder), listing)
            val records = current().updateFolder(record) + (spaceId to record)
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
        val item = records[spaceId] ?: return@withLock
        val age = System.currentTimeMillis() - (item.listing?.checkedAt ?: 0L)
        if (!force && age in 0 until foregroundIntervalMillis / 2) return@withLock

        val linked = records.spacesFor(item.link)
        report(linked, Status(refreshing = true, issue = statuses.value[spaceId]?.issue))
        try {
            val session = access.renew(item.link.account)
            val listing = access.read(session) { api.listing(it, item.link.folder.ref) }
            commit(records.updateFolder(SavedSpaceDrive(SpaceDriveLink(session.account, listing.folder), listing)))
            report(linked, Status())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val issue = (failure as? SpaceConnectionFailure)?.issue ?: SpaceConnectionIssue.UNAVAILABLE
            report(linked, Status(issue = issue))
            if (issue.requiresNewConnection() && item.listing != null) {
                try {
                    commit(records.updateFolder(item.copy(listing = null)))
                } catch (_: SpaceConnectionFailure) {
                    // The connection issue hides the previous listing during this session.
                }
            }
        } finally {
            val last = statuses.value[spaceId]
            if (last?.refreshing == true) report(linked, last.copy(refreshing = false))
        }
    }

    private fun report(spaces: Set<String>, status: Status) {
        statuses.update { it + spaces.associateWith { status } }
    }

    private suspend fun current() = saved.value ?: withContext(Dispatchers.IO) { disk.read() }
        .also { saved.value = it }

    private suspend fun commit(records: Map<String, SavedSpaceDrive>, reschedule: Boolean = false) = withContext(Dispatchers.IO) {
        disk.write(records)
        saved.value = records
        if (reschedule) schedule(records.isNotEmpty())
    }

    companion object {
        @Volatile private var shared: SpaceDriveRepository? = null

        fun get(context: Context): SpaceDriveRepository = shared ?: synchronized(this) {
            shared ?: context.applicationContext.let { app ->
                SpaceDriveRepository(
                    app.noBackupFilesDir.resolve("space-drive"),
                    GoogleSpaceAuthorization(app, SPACE_DRIVE_SCOPE),
                    GoogleDriveApi(),
                    schedule = { SpaceDriveSyncJob.schedule(app, it) },
                ).also { shared = it }
            }
        }
    }
}

private val SpaceDriveLink.key get() = account.id to folder.ref.id

private fun Map<String, SavedSpaceDrive>.spacesFor(link: SpaceDriveLink) = filterValues { it.link.key == link.key }.keys

private fun Map<String, SavedSpaceDrive>.updateFolder(record: SavedSpaceDrive) =
    mapValues { (_, existing) -> if (existing.link.key == record.link.key) record else existing }

private fun SpaceConnectionIssue.requiresNewConnection() =
    this == SpaceConnectionIssue.SIGN_IN_REQUIRED || this == SpaceConnectionIssue.RESOURCE_UNAVAILABLE

private data class SavedSpaceDrive(val link: SpaceDriveLink, val listing: SpaceDriveListing?)

private class SpaceDriveDisk(directory: File) {
    private val file = SpaceConnectionFile(directory.resolve("folders.json"))

    fun read(): Map<String, SavedSpaceDrive> {
        val json = file.read() ?: return emptyMap()
        return try {
            json.keys().asSequence().associateWith { spaceId ->
                val item = json.getJSONObject(spaceId)
                val account = SpaceAccount(item.getString("accountId"), item.getString("email"))
                val ref = SpaceDriveFolderRef(item.getString("folderId"), item.optString("resourceKey").takeIf(String::isNotBlank),
                    item.optString("driveId").takeIf(String::isNotBlank))
                val folder = SpaceDriveFolder(ref, item.getString("folderName"))
                val listing = item.optJSONArray("files")?.let { files ->
                    SpaceDriveListing(folder, List(files.length()) { index ->
                        val entry = files.getJSONObject(index)
                        SpaceDriveFile(entry.getString("id"), entry.getString("name"), entry.getString("mimeType"),
                            entry.optLong("modifiedAt").takeUnless { entry.isNull("modifiedAt") }, entry.getString("openUrl"))
                    }, item.getLong("checkedAt"))
                }
                SavedSpaceDrive(SpaceDriveLink(account, folder), listing)
            }
        } catch (_: Exception) {
            throw SpaceConnectionFailure(SpaceConnectionIssue.STORAGE)
        }
    }

    fun write(records: Map<String, SavedSpaceDrive>) {
        val json = JSONObject()
        records.forEach { (spaceId, item) ->
            val (account, folder) = item.link
            val entry = JSONObject().put("accountId", account.id).put("email", account.label)
                .put("folderId", folder.ref.id).put("folderName", folder.name).put("resourceKey", folder.ref.resourceKey)
                .put("driveId", folder.ref.driveId)
            item.listing?.let { listing ->
                entry.put("checkedAt", listing.checkedAt).put("files", JSONArray(listing.files.map { driveFile ->
                    JSONObject().put("id", driveFile.id).put("name", driveFile.name).put("mimeType", driveFile.mimeType)
                        .put("modifiedAt", driveFile.modifiedAt).put("openUrl", driveFile.openUrl)
                }))
            }
            json.put(spaceId, entry)
        }
        file.write(json)
    }
}
