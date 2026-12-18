package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.geniex.GenieXModel
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Composable
internal fun ModelInventoryDialog(
    controller: ModelCenterController,
    prefs: SettingsPreferences,
    onClose: () -> Unit,
) {
    val registry by prefs.modelInventoryRegistryFlow.collectAsState(initial = null)
    val operation by controller.state.collectAsState()
    var snapshot by remember { mutableStateOf<ModelInventorySnapshot?>(null) }
    var checking by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var delete by remember { mutableStateOf<GenieXModel?>(null) }
    LaunchedEffect(registry, operation.running, refresh) {
        val current = registry ?: return@LaunchedEffect
        if (operation.running) return@LaunchedEffect
        checking = true
        error = false
        try {
            snapshot = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                controller.inventory(current) { job.ensureActive() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            snapshot = null
            error = true
        } finally {
            checking = false
        }
    }
    val current = snapshot
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("モデルの保存状況") },
        text = {
            Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()).testTag("model-inventory"),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (operation.running) Text("モデルの操作中です。完了後に一覧を更新します。")
                else if (checking) Text("保存状況を確認中…")
                if (error) Text("保存状況を確認できません。更新をお試しください。", color = MaterialTheme.colorScheme.error)
                if (current != null) {
                    Text("管理対象データ：${formatInventorySize(current.storedBytes)}", style = MaterialTheme.typography.titleMedium)
                    Text("うち途中データ：${formatInventorySize(current.partialBytes)}")
                    Text("端末の空き容量：${formatInventorySize(current.availableBytes)}")
                    Text("既知のモデルファイルだけを計上（同一路径は重複集計しません）。APK同梱分・全アプリ容量・過去の未管理データは含みません。ハッシュの再検証や推論は行っていません。",
                        style = MaterialTheme.typography.bodySmall)
                    current.entries.forEach { entry ->
                        HorizontalDivider()
                        Text("${entry.role.name} · ${entry.title}", style = MaterialTheme.typography.titleSmall)
                        Text("${entry.status.label}${if (entry.selected) " · 選択中（保護）" else ""} · ${formatInventorySize(entry.bytes)}",
                            style = MaterialTheme.typography.bodyMedium)
                        entry.version?.let { Text("版：$it", style = MaterialTheme.typography.bodySmall) }
                        entry.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        entry.removable?.let { model ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                                TextButton(enabled = !operation.running && !checking && !error,
                                    onClick = { delete = model }, modifier = Modifier.testTag("inventory-delete")) { Text("未選択モデルを削除") }
                            }
                        }
                    }
                }
                operation.message?.let { Text(it, color = if (operation.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("閉じる") } },
        dismissButton = { TextButton(enabled = !operation.running && !checking, onClick = { refresh++ }) { Text("更新") } },
    )
    delete?.let { model ->
        AlertDialog(
            onDismissRequest = { delete = null },
            title = { Text("モデルを削除しますか？") },
            text = { Text("${model.displayName} と、このモデル専用のmmprojを削除します。選択中・他の登録が参照しているファイルは保護されます。") },
            confirmButton = { TextButton(enabled = !operation.running, onClick = {
                delete = null
                controller.deleteRegistered(model)
            }) { Text("削除") } },
            dismissButton = { TextButton(onClick = { delete = null }) { Text("キャンセル") } },
        )
    }
}

internal fun formatInventorySize(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> String.format(Locale.JAPAN, "%.2f GB", bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> String.format(Locale.JAPAN, "%.2f MB", bytes / 1_000_000.0)
    bytes >= 1_000L -> String.format(Locale.JAPAN, "%.2f KB", bytes / 1_000.0)
    else -> "$bytes B"
}
