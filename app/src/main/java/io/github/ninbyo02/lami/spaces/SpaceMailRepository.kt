package io.github.ninbyo02.lami.spaces

import android.content.Context
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class SpaceMailInbox(
    val account: SpaceAccount? = null,
    val inbox: MailInbox? = null,
    val refreshing: Boolean = false,
    val issue: SpaceConnectionIssue? = null,
)

internal class SpaceMailRepository(
    directory: File,
    val authorization: SpaceAuthorization,
    private val api: SpaceMailApi,
    private val schedule: (Boolean) -> Unit,
    val foregroundIntervalMillis: Long = 60_000,
) {
    private val disk = SpaceMailDisk(directory)
    private val lock = Mutex()
    private val saved = MutableStateFlow<SpaceMailData?>(null)
    private data class Status(val refreshing: Boolean = false, val issue: SpaceConnectionIssue? = null)
    private val statuses = MutableStateFlow<Map<String, Status>>(emptyMap())

    fun observe(spaceId: String): Flow<SpaceMailInbox> = combine(saved, statuses) { data, updates ->
        val accountId = data?.links?.get(spaceId)
        val status = accountId?.let(updates::get)
        SpaceMailInbox(
            account = accountId?.let { SpaceAccount(it, data.accountLabels[it] ?: it) },
            inbox = accountId?.let { data.inboxes[it] }?.takeUnless { status?.issue == SpaceConnectionIssue.SIGN_IN_REQUIRED },
            refreshing = status?.refreshing == true,
            issue = status?.issue,
        )
    }.distinctUntilChanged()

    suspend fun load() {
        lock.withLock { schedule(current().links.isNotEmpty()) }
    }

    suspend fun connect(spaceId: String, token: SpaceAccessGrant.Token) {
        require(isSpaceId(spaceId))
        lock.withLock {
            val snapshot = api.snapshot(token, expectedAccount = null, previous = null)
            val data = current()
            val account = snapshot.account
            val links = data.links + (spaceId to account.id)
            val remaining = links.values.toSet()
            val labels = data.accountLabels + (account.id to account.label)
            val inboxes = data.inboxes + (account.id to snapshot.inbox)
            commit(SpaceMailData(links, inboxes.filterKeys { it in remaining }, labels.filterKeys { it in remaining }), reschedule = true)
            statuses.update { (it - account.id).filterKeys { id -> id in remaining } }
            data.links[spaceId]?.takeUnless { it in remaining }?.let { authorization.forget(it) }
        }
    }

    suspend fun disconnect(spaceId: String) {
        lock.withLock {
            val data = current()
            val account = data.links[spaceId] ?: return
            val links = data.links - spaceId
            val remaining = links.values.toSet()
            commit(SpaceMailData(links, data.inboxes.filterKeys { it in remaining }, data.accountLabels.filterKeys { it in remaining }), reschedule = true)
            statuses.update { it.filterKeys { id -> id in remaining } }
            if (account !in remaining) authorization.forget(account)
        }
    }

    suspend fun refreshConnected() {
        val accounts = lock.withLock { current().links.values.distinct() }
        accounts.forEach { refresh(it) }
    }

    suspend fun refresh(accountId: String, force: Boolean = false) {
        lock.withLock {
            val data = current()
            if (accountId !in data.links.values) return
            val previous = data.inboxes[accountId]
            val age = System.currentTimeMillis() - (previous?.checkedAt ?: 0)
            if (!force && age in 0 until foregroundIntervalMillis / 2) return
            report(accountId, Status(refreshing = true, issue = statuses.value[accountId]?.issue))
            try {
                val snapshot = refreshInbox(accountId, previous)
                commit(data.copy(
                    inboxes = data.inboxes + (accountId to snapshot.inbox),
                    accountLabels = data.accountLabels + (accountId to snapshot.account.label),
                ))
                report(accountId, Status())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val issue = (failure as? SpaceConnectionFailure)?.issue ?: SpaceConnectionIssue.UNAVAILABLE
                report(accountId, Status(issue = issue))
                if (issue == SpaceConnectionIssue.SIGN_IN_REQUIRED && previous != null) {
                    try {
                        commit(data.copy(inboxes = data.inboxes - accountId))
                    } catch (_: SpaceConnectionFailure) {
                        // Keep the unauthorized snapshot hidden if the disk cannot be written.
                    }
                }
            } finally {
                val status = statuses.value[accountId]
                if (status?.refreshing == true) report(accountId, status.copy(refreshing = false))
            }
        }
    }

    private suspend fun refreshInbox(accountId: String, previous: MailInbox?): MailSnapshot {
        val token = authorization.renew(accountId)
        return try {
            api.snapshot(token, accountId, previous)
        } catch (failure: SpaceConnectionFailure) {
            if (failure.status != 401) throw failure
            api.snapshot(authorization.renew(accountId, rejectedToken = token), accountId, previous)
        }
    }

    private fun report(accountId: String, status: Status) {
        statuses.update { it + (accountId to status) }
    }

    private suspend fun current(): SpaceMailData = saved.value ?: withContext(Dispatchers.IO) { disk.read() }
        .also { saved.value = it }

    private suspend fun commit(data: SpaceMailData, reschedule: Boolean = false) = withContext(Dispatchers.IO) {
        disk.write(data)
        saved.value = data
        if (reschedule) schedule(data.links.isNotEmpty())
    }

    companion object {
        private val shared = mutableMapOf<SpaceMailProvider, SpaceMailRepository>()

        fun get(context: Context, provider: SpaceMailProvider): SpaceMailRepository = synchronized(shared) {
            shared.getOrPut(provider) {
                val app = context.applicationContext
                val (authorization, api) = when (provider) {
                    SpaceMailProvider.GMAIL -> GoogleSpaceAuthorization(app, SPACE_GMAIL_SCOPE) to GmailApi()
                    SpaceMailProvider.HOTMAIL -> MicrosoftMailAuthorization(app) to HotmailApi()
                }
                SpaceMailRepository(
                    app.noBackupFilesDir.resolve("space-${provider.tag}"),
                    authorization,
                    api,
                    schedule = { SpaceMailSyncJob.schedule(app, provider, it) },
                )
            }
        }
    }
}

private data class SpaceMailData(
    val links: Map<String, String> = emptyMap(),
    val inboxes: Map<String, MailInbox> = emptyMap(),
    val accountLabels: Map<String, String> = emptyMap(),
)

private class SpaceMailDisk(directory: File) {
    private val file = SpaceConnectionFile(directory.resolve("inboxes.json"))

    fun read(): SpaceMailData {
        val json = file.read() ?: return SpaceMailData()
        return try {
            val links = json.getJSONObject("links").let { items -> items.keys().asSequence().associateWith(items::getString) }
            val labels = json.optJSONObject("accountLabels")?.let { items -> items.keys().asSequence().associateWith(items::getString) }.orEmpty()
            val inboxes = json.getJSONObject("inboxes").let { items ->
                items.keys().asSequence().associateWith { account ->
                    val inbox = items.getJSONObject(account)
                    val messages = inbox.getJSONArray("messages")
                    MailInbox(inbox.optString("historyId").takeUnless(String::isEmpty), inbox.getLong("checkedAt"), List(messages.length()) { index ->
                        val entry = messages.getJSONObject(index)
                        SpaceMailMessage(entry.getString("id"), entry.getString("sender"), entry.getString("subject"),
                            entry.getLong("receivedAt"), entry.getBoolean("unread"))
                    })
                }
            }
            SpaceMailData(links, inboxes, labels)
        } catch (_: Exception) {
            throw SpaceConnectionFailure(SpaceConnectionIssue.STORAGE)
        }
    }

    fun write(data: SpaceMailData) {
        val inboxes = JSONObject()
        data.inboxes.forEach { (account, inbox) ->
            val messages = JSONArray(inbox.messages.map { entry ->
                JSONObject().put("id", entry.id).put("sender", entry.sender).put("subject", entry.subject)
                    .put("receivedAt", entry.receivedAt).put("unread", entry.unread)
            })
            inboxes.put(account, JSONObject().put("historyId", inbox.historyId).put("checkedAt", inbox.checkedAt).put("messages", messages))
        }
        file.write(JSONObject().put("links", JSONObject(data.links)).put("inboxes", inboxes)
            .put("accountLabels", JSONObject(data.accountLabels)))
    }
}
