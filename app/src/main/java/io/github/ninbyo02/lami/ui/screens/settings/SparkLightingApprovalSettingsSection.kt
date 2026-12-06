package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettingsStore
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionMode
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionStore
import io.github.ninbyo02.lami.infrared.createAndroidRemoteControlApi
import io.github.ninbyo02.lami.ui.screens.home.SparkLightingApprovalStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class PermissionRow(
    val deviceId: String,
    val revision: String,
    val name: String,
    val mode: RemoteChatPermissionMode?,
    val legacyCount: Int,
    val readable: Boolean,
) {
    val label: String
        get() = when {
            !readable -> "許可を読み込めませんでした"
            mode != null -> mode.label()
            legacyCount > 0 -> "${legacyCount}操作を許可済み"
            else -> RemoteChatPermissionMode.CONFIRM.label()
        }
}

@Composable
internal fun SparkLightingApprovalSettingsSection() {
    val context = LocalContext.current.applicationContext
    val api = remember(context) { createAndroidRemoteControlApi(context) { false } }
    val permissions = remember(context) { RemoteChatPermissionStore(context) }
    val legacy = remember(context) { SparkLightingApprovalStore(context) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var open by rememberSaveable { mutableStateOf(false) }
    var rows by remember(context) { mutableStateOf<List<PermissionRow>?>(null) }
    var selected by remember(context) { mutableStateOf<PermissionRow?>(null) }
    var loadError by remember(context) { mutableStateOf<String?>(null) }
    var saveError by remember(context) { mutableStateOf<String?>(null) }
    var saving by remember(context) { mutableStateOf(false) }
    var refresh by remember(context) { mutableIntStateOf(0) }

    DisposableEffect(context, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh++
        }
        val inputs = listOf(InfraredRemoteStore.PREFERENCES_NAME, InfraredTransmitSettingsStore.PREFERENCES_NAME)
            .map { context.getSharedPreferences(it, Context.MODE_PRIVATE) }
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh++ }
        lifecycle.addObserver(observer)
        inputs.forEach { it.registerOnSharedPreferenceChangeListener(listener) }
        onDispose {
            lifecycle.removeObserver(observer)
            inputs.forEach { it.unregisterOnSharedPreferenceChangeListener(listener) }
        }
    }
    LaunchedEffect(context, refresh, saving) {
        if (saving) return@LaunchedEffect
        try {
            val (availableRows, earlierPermissionsUnreadable) = withContext(Dispatchers.IO) {
                val catalog = api.catalog()
                check(catalog.ok)
                val previous = runCatching { legacy.approvals() }
                val prior = previous.getOrDefault(emptyList()).groupBy { it.deviceId to it.deviceRevision }
                val registered = catalog.devices.filter { it.actions.isNotEmpty() || it.supportsAcState }.map { device ->
                    val actionIds = device.actions.filter { it.canSend }.mapTo(hashSetOf()) { it.id }
                    val count = prior[device.id to device.revision].orEmpty()
                        .distinctBy { it.actionId }.count { it.actionId in actionIds }
                    val mode = runCatching { permissions.mode(device.id, device.revision) }
                    PermissionRow(device.id, device.revision, device.name, mode.getOrNull(), count, mode.isSuccess)
                }
                registered to previous.isFailure
            }
            rows = availableRows
            loadError = if (earlierPermissionsUnreadable) "以前の許可を読み込めませんでした。" else null
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            rows = null
            loadError = "家電操作の許可を読み込めませんでした。"
        }
    }

    fun saveMode(target: PermissionRow, mode: RemoteChatPermissionMode) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                saveError = withContext(Dispatchers.IO) {
                    val catalog = api.catalog()
                    val device = catalog.devices.singleOrNull { it.id == target.deviceId }
                    when {
                        !catalog.ok -> "機器の設定を読み込めませんでした。"
                        device?.revision != target.revision -> "機器の登録内容か送信先が変わりました。設定し直してください。"
                        !permissions.set(target.deviceId, target.revision, mode) -> "許可を保存できませんでした。"
                        else -> null
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                saveError = "許可を保存できませんでした。"
            } finally {
                selected = null
                saving = false
                refresh++
            }
        }
    }

    val summary = when {
        loadError != null -> loadError
        rows == null -> "読み込み中…"
        rows.orEmpty().isEmpty() -> "設定できる機器がありません"
        else -> "${rows.orEmpty().size}台の確認方法を設定"
    }
    Card(Modifier.fillMaxWidth().testTag("spark-lighting-approval-settings")) {
        SettingsNavRowItem(
            headline = "チャットの操作許可",
            supporting = summary,
            leadingIcon = Icons.Filled.Lock,
            onClick = { open = true },
            testTag = "remote-chat-permissions-entry",
        )
    }

    if (open) {
        AlertDialog(
            onDismissRequest = { if (!saving && selected == null) open = false },
            title = { Text("チャットの操作許可") },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    if (rows?.isEmpty() == true) {
                        Text("操作を登録すると、ここで許可を設定できます。")
                    } else if (rows == null && loadError == null) {
                        Text("読み込み中…")
                    }
                    rows.orEmpty().forEach { row ->
                        SettingsNavRowItem(
                            headline = row.name,
                            supporting = row.label,
                            leadingIcon = null,
                            enabled = row.readable && !saving,
                            testTag = "remote-chat-permission-${row.deviceId}",
                            onClick = {
                                saveError = null
                                selected = row
                            },
                        )
                    }
                    (saveError ?: loadError)?.let { error ->
                        Text(error, Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !saving && selected == null, onClick = { open = false }) { Text("閉じる") }
            },
        )
    }

    selected?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!saving) selected = null },
            title = { Text(target.name) },
            text = {
                Column(Modifier.selectableGroup()) {
                    RemoteChatPermissionMode.entries.forEach { mode ->
                        val checked = target.mode == mode ||
                            (target.mode == null && target.legacyCount == 0 && mode == RemoteChatPermissionMode.CONFIRM)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .selectable(checked, enabled = !saving, role = Role.RadioButton) {
                                    saveMode(target, mode)
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            RadioButton(checked, onClick = null, enabled = !saving)
                            Column {
                                Text(mode.label(), style = MaterialTheme.typography.bodyLarge)
                                Text(mode.description(), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(enabled = !saving, onClick = { selected = null }) { Text("閉じる") } },
        )
    }
}

private fun RemoteChatPermissionMode.label(): String = when (this) {
    RemoteChatPermissionMode.DAILY -> "そのまま操作"
    RemoteChatPermissionMode.CONFIRM -> "毎回確認"
    RemoteChatPermissionMode.OFF -> "チャット操作オフ"
}

private fun RemoteChatPermissionMode.description(): String = when (this) {
    RemoteChatPermissionMode.DAILY -> "指示された日常操作をすぐ実行"
    RemoteChatPermissionMode.CONFIRM -> "送信前に操作内容を確認"
    RemoteChatPermissionMode.OFF -> "チャットからの操作を停止"
}
