package io.github.ninbyo02.lami.ui.screens.settings

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.models.PublicModelBundle
import java.util.Locale

@Composable
internal fun rememberPublicModelImportController(
    withModelImport: suspend (suspend () -> Unit) -> Unit,
): PublicModelImportController {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentWithModelImport by rememberUpdatedState(withModelImport)
    val controller = remember(context, scope) {
        PublicModelImportController(context, scope) { operation -> currentWithModelImport(operation) }
    }
    DisposableEffect(controller) {
        onDispose { controller.close() }
    }
    DisposableEffect(controller, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) controller.refresh()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return controller
}

@Composable
internal fun PublicModelImportSettingsSection(controller: PublicModelImportController) {
    val state by controller.state.collectAsState()
    var pendingBundleId by rememberSaveable { mutableStateOf<String?>(null) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val bundle = PublicModelBundle.entries.firstOrNull { it.id == pendingBundleId }
        pendingBundleId = null
        if (uri != null && bundle != null) controller.importFolder(bundle, uri)
    }
    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val bundle = PublicModelBundle.entries.firstOrNull { it.id == pendingBundleId }
        pendingBundleId = null
        if (uri != null && bundle != null) controller.importZip(bundle, uri)
    }
    PublicModelImportSettingsContent(
        state = state,
        onSelect = controller::select,
        onChooseFolder = {
            pendingBundleId = state.selected.id
            try {
                folderPicker.launch(null)
            } catch (_: ActivityNotFoundException) {
                pendingBundleId = null
                controller.pickerFailed()
            }
        },
        onChooseZip = {
            pendingBundleId = state.selected.id
            try {
                zipPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
            } catch (_: ActivityNotFoundException) {
                pendingBundleId = null
                controller.pickerFailed()
            }
        },
        onCancel = controller::cancel,
        onRefresh = controller::refresh,
    )
}

@Composable
internal fun PublicModelImportSettingsContent(
    state: PublicModelImportUiState,
    onSelect: (PublicModelBundle) -> Unit,
    onChooseFolder: () -> Unit,
    onChooseZip: () -> Unit,
    onCancel: () -> Unit,
    onRefresh: () -> Unit,
) {
    val selected = state.options.firstOrNull { it.bundle == state.selected }
    val canImport = !state.busy && selected != null
    Card(modifier = Modifier.fillMaxWidth().testTag("public-model-import")) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("音声・補助モデルの取り込み", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = onRefresh, enabled = !state.busy, modifier = Modifier.testTag("public-model-import-refresh")) {
                    Text("更新")
                }
            }
            Text(
                "配布フォルダまたはZIPを選びます。Light5は基本セットを先に取り込み、GPU・NPU用データは必要な場合に追加してください。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(modifier = Modifier.selectableGroup()) {
                state.options.forEach { option ->
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .testTag("public-model-import-option-${option.bundle.id}")
                            .selectable(selected = option.bundle == state.selected, enabled = !state.busy,
                                role = Role.RadioButton, onClick = { onSelect(option.bundle) })
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected = option.bundle == state.selected, onClick = null, enabled = !state.busy)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(option.bundle.label, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                option.bundle.detail + (option.bundle.totalBytes?.let { " · 保存容量 ${formatPublicModelBytes(it)}" }
                                    ?: " · 容量は配布ファイルをご確認ください。"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                when (option.installed) {
                                    true -> "取り込み済み"
                                    false -> "未取り込み"
                                    null -> if (state.checking || state.importing) "保存状態を確認中…" else "保存状態が未確認です"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.testTag("public-model-import-status-${option.bundle.id}"),
                            )
                            if (option.blockedReason != null) {
                                Text(option.blockedReason, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.testTag("public-model-import-unavailable-${option.bundle.id}"))
                            } else if (option.installed == true) {
                                Text(
                                    if (option.bundle == PublicModelBundle.LAYA_SM8750) "実行条件の確認を通過しました"
                                    else "試聴で動作を確認してください",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }
            if (selected?.blockedReason != null) {
                Text("モデルは保存できます。利用には、上に表示した条件を満たす必要があります。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onChooseFolder, enabled = canImport, modifier = Modifier.weight(1f).testTag("public-model-import-folder")) {
                    Text("フォルダを選ぶ")
                }
                OutlinedButton(onClick = onChooseZip, enabled = canImport, modifier = Modifier.weight(1f).testTag("public-model-import-zip")) {
                    Text("ZIPを選ぶ")
                }
            }
            if (state.checking) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            if (state.importing) {
                val progress = state.progress
                if (progress != null && progress.totalBytes > 0) {
                    LinearProgressIndicator(progress = { (progress.copiedBytes.toFloat() / progress.totalBytes).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(if (state.cancelling) "取り込みを中止しています…" else progress?.phase ?: "取り込みを準備しています…",
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("public-model-import-progress"))
                if (progress != null && progress.totalBytes > 0) {
                    Text("${formatPublicModelBytes(progress.copiedBytes)} / ${formatPublicModelBytes(progress.totalBytes)}",
                        style = MaterialTheme.typography.bodySmall)
                } else if (progress != null && progress.copiedBytes > 0) {
                    Text("${formatPublicModelBytes(progress.copiedBytes)} をコピー済み", style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = onCancel, enabled = !state.cancelling, modifier = Modifier.testTag("public-model-import-cancel")) {
                    Text("取り込みを中止")
                }
            }
            state.message?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("public-model-import-message"))
            }
            state.error?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("public-model-import-error"))
            }
            Text(
                "音声を取り込んだ後は、下の「音声モデル試聴」で声を確認し、「チャットの読み上げに適用」を選んでください。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatPublicModelBytes(bytes: Long): String =
    String.format(Locale.JAPAN, "%.1f MB", bytes.coerceAtLeast(0).toDouble() / 1_000_000.0)
