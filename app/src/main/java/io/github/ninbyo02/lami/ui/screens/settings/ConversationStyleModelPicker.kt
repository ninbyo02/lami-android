package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.conversation.*
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.fetchAvailableModelsFromServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Read only existing registered inference models. ASR/TTS/projectors are not chat destinations. */
internal fun conversationStyleLocalTargets(
    registered: Collection<GenieXModel>,
    routing: LocalModelRoutingSettings,
): List<ConversationStyleModelTarget> {
    fun target(path: String?, name: String?, engine: String): ConversationStyleModelTarget? {
        val identity = ConversationStyleSettings.localIdentity(path) ?: return null
        val file = File(requireNotNull(path)).name
        return ConversationStyleModelTarget(identity, name?.takeIf(String::isNotBlank) ?: file, "$engine / $file", true)
    }
    val genieX = (registered + listOfNotNull(routing.genieX.shared, routing.genieX.legacyNpu, routing.genieX.legacyGeneric))
        .mapNotNull { target(it.path, it.displayName, "GenieX") }
    val targets = (genieX + listOfNotNull(
        target(routing.npuModelPath, routing.npuModelDisplayName, "LiteRT-LM / NPU"),
        target(routing.genericModelPath, routing.genericModelDisplayName, "LiteRT-LM / CPU・GPU"),
    )).distinctBy { it.identity.key }
    val counts = targets.groupingBy { it.label }.eachCount()
    return targets.map { target ->
        if ((counts[target.label] ?: 0) > 1)
            target.copy(label = "${target.label} [${target.identity.key.takeLast(8)}]")
        else target
    }.sortedBy { it.label.lowercase() }
}

private data class StyleServer(val url: String, val label: String, val active: Boolean)
private data class StyleRemoteCatalog(
    val url: String? = null,
    val targets: List<ConversationStyleModelTarget> = emptyList(),
    val loading: Boolean = false,
    val failed: Boolean = false,
)

/** The picker never changes the active endpoint, loads a model, makes an inference request,
 * or connects to other endpoints automatically. Only the selected saved service is queried.
 */
@Composable
internal fun ConversationStyleModelPicker(
    preferences: SettingsPreferences,
    local: Boolean,
    selected: ConversationStyleModelTarget?,
    onSelect: (ConversationStyleModelTarget?) -> Unit,
    localTargetsOverride: List<ConversationStyleModelTarget>? = null,
) {
    val context = LocalContext.current.applicationContext
    val database = remember(context) { AppDatabase.getDatabase(context) }
    val registered by preferences.genieXModelsFlow.collectAsState(initial = emptyMap())
    val routing by preferences.localModelRoutingSettingsFlow.collectAsState(initial = LocalModelRoutingSettings())
    val localTargets = remember(registered, routing, localTargetsOverride) {
        localTargetsOverride ?: conversationStyleLocalTargets(registered.values, routing)
    }
    var manual by remember(local) { mutableStateOf(false) }
    var manualValue by remember(local) { mutableStateOf("") }
    var serverExpanded by remember { mutableStateOf(false) }
    var modelExpanded by remember { mutableStateOf(false) }
    var query by remember(local) { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var serverUrl by remember { mutableStateOf<String?>(null) }

    val servers by produceState<List<StyleServer>>(emptyList(), local, manual, refresh) {
        if (!local && !manual) {
            value = try { withContext(Dispatchers.IO) {
                val hosts = database.serverProfileDao().hosts().associateBy { it.id }
                database.baseUrlDao().getAll()
                    .filter { it.provider != RemoteProvider.CODEX.storageValue }
                    .sortedWith(compareByDescending<io.github.ninbyo02.lami.db.entity.BaseUrl> { it.isActive }.thenBy { it.id })
                    .distinctBy { it.url.trimEnd('/') }
                    .map { endpoint ->
                        val service = endpoint.label?.takeIf { it.isNotBlank() } ?: RemoteProvider.fromStorage(endpoint.provider).displayName
                        // Do not expose connection credentials or raw URLs in style exports.
                        StyleServer(endpoint.url, listOfNotNull(endpoint.hostId?.let(hosts::get)?.name, "$service (#${endpoint.id})").joinToString(" / "), endpoint.isActive)
                    }
            } } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
    val server = servers.firstOrNull { it.url == serverUrl } ?: servers.firstOrNull()
    val remote by produceState(StyleRemoteCatalog(), local, manual, server, refresh) {
        if (local || manual || server == null) {
            value = StyleRemoteCatalog()
            return@produceState
        }
        value = StyleRemoteCatalog(server.url, loading = true)
        val result = try { withContext(Dispatchers.IO) {
            val profile = preferences.remoteProfileFor(server.url)
            val previous = ModelPreferenceRepository(database.modelPreferenceDao()).getSelectedModel(server.url)
            if (profile.provider == RemoteProvider.CODEX) return@withContext StyleRemoteCatalog(server.url, failed = true)
            val models = try {
                fetchAvailableModelsFromServer(server.url, profile.provider, profile.connection).map { it.name }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            val names = models ?: listOfNotNull(previous)
            StyleRemoteCatalog(
                url = server.url, failed = models == null,
                targets = names.distinct().mapNotNull { name ->
                    val id = profile.conversationStyleIdentity(server.url, name) ?: return@mapNotNull null
                    if (id.key.length > 340 || name.any(Char::isISOControl)) return@mapNotNull null
                    ConversationStyleModelTarget(id, name, server.label, false)
                }.sortedBy { it.label.lowercase() },
            )
        } } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            StyleRemoteCatalog(server.url, failed = true)
        }
        value = result
    }
    TextButton(onClick = {
        manual = !manual
        query = ""
        manualValue = ""
        onSelect(null)
    }) { Text(if (manual) "登録済みモデルから選ぶ" else "手動入力（上級者向け）") }

    if (manual) {
        Text("手入力は旧形式の共通モデル名設定です。同名モデル間で共有されます。", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(manualValue, {
            manualValue = it
            val key = if (local) ConversationStyleSettings.localModelKey(it.trim()) else ConversationStyleSettings.remoteModelKey(it)
            onSelect(key?.let { k -> ConversationStyleModelTarget(ConversationStyleModelIdentity(k), k.substringAfter(':'), "手動入力", local) })
        }, label = { Text(if (local) "モデルファイル名" else "モデルID") }, singleLine = true)
        return
    }

    if (!local) {
        Box {
            OutlinedButton(onClick = { serverExpanded = true }, enabled = servers.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                Text(server?.label ?: "登録済みサーバーがありません")
            }
            DropdownMenu(expanded = serverExpanded, onDismissRequest = { serverExpanded = false }) {
                servers.forEach { item ->
                    DropdownMenuItem(text = { Text(item.label + if (item.active) "（選択中）" else "") }, onClick = {
                        serverExpanded = false
                        serverUrl = item.url
                        query = ""
                        onSelect(null)
                    })
                }
            }
        }
        TextButton(onClick = { refresh++; onSelect(null) }) { Text("モデル一覧を更新") }
        if (remote.loading) Text("モデル一覧を取得中…", style = MaterialTheme.typography.bodySmall)
        if (remote.failed && remote.url == server?.url) Text(
            "接続できません。前回選択したモデルがあれば表示します。手動入力も可能です。",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    val targets = if (local) localTargets else remote.targets.takeIf { remote.url == server?.url }.orEmpty()
    if (targets.isEmpty()) {
        if (local || !remote.loading) Text("選択可能な登録済みモデルがありません。", style = MaterialTheme.typography.bodySmall)
    } else {
        OutlinedTextField(query, { query = it }, label = { Text("モデルを検索") }, singleLine = true,
            modifier = Modifier.fillMaxWidth())
        Box {
            OutlinedButton(onClick = { modelExpanded = true }, modifier = Modifier.fillMaxWidth().testTag("conversation-style-model-picker")) {
                Text(selected?.label ?: "モデルを選択")
            }
            DropdownMenu(expanded = modelExpanded, onDismissRequest = { modelExpanded = false }, modifier = Modifier.heightIn(max = 300.dp)) {
                val filtered = targets.filter { it.label.contains(query, true) || it.detail.contains(query, true) }
                if (filtered.isEmpty()) DropdownMenuItem(text = { Text("一致するモデルがありません") }, enabled = false, onClick = {})
                filtered.forEach { item ->
                    DropdownMenuItem(text = { Column {
                        Text(item.label)
                        Text(item.detail, style = MaterialTheme.typography.bodySmall)
                    } }, onClick = { modelExpanded = false; onSelect(item) })
                }
            }
        }
    }
}
