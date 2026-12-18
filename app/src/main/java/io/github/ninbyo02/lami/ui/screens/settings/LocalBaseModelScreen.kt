package io.github.ninbyo02.lami.ui.screens.settings

import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.isGgufModelName
import io.github.ninbyo02.lami.geniex.isLiteRtModelName
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class PendingModelImport(
    val documents: List<LocalModelDocument>,
    val availableBytes: Long,
    val projectorFor: GenieXModel?,
) {
    val totalBytes = documents.map { it.size }.takeIf { it.all { size -> size != null } }
        ?.sumOf { checkNotNull(it) }
}

@Composable
fun LocalBaseModelScreen(navController: NavController) {
    LocalModelScreen(navController, LocalModelSlot.NpuPreview)
}

@Composable
fun LocalGenericFallbackModelScreen(navController: NavController) {
    LocalModelScreen(navController, LocalModelSlot.GenericFallback)
}

@Composable
private fun LocalModelScreen(navController: NavController, slot: LocalModelSlot) {
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            SettingsTopAppBar(title = slot.title, onBack = { navController.popBackStack() })
        },
    ) { insets ->
        Column(
            modifier = Modifier.padding(insets).consumeWindowInsets(insets)
                .verticalScroll(rememberScrollState()).padding(16.dp),
        ) {
            LocalModelSlotCard(slot)
        }
    }
}

@Composable
internal fun LocalModelSlotCard(slot: LocalModelSlot, highlighted: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { SettingsPreferences(context) }
    val routing by prefs.localModelRoutingSettingsFlow.collectAsState(initial = LocalModelRoutingSettings())
    val isGenieX = slot == LocalModelSlot.GenieXShared
    val selection = routing.genieX
    val (displayName, filePath) = when (slot) {
        LocalModelSlot.GenieXShared -> selection.shared?.displayName to selection.shared?.path
        LocalModelSlot.NpuPreview -> routing.npuModelDisplayName to routing.npuModelPath
        LocalModelSlot.GenericFallback -> routing.genericModelDisplayName to routing.genericModelPath
    }
    val registered = if (isGenieX) {
        prefs.genieXModelsFlow.collectAsState(initial = emptyMap()).value
    } else emptyMap()
    val selectedGenieXModels = listOfNotNull(selection.shared, selection.legacyNpu, selection.legacyGeneric)
        .distinctBy(GenieXModel::path)
    val hasDifferentLegacyModels = isGenieX && selectedGenieXModels.size > 1
    val hasModel = isValidSavedLocalModelInfo(displayName, filePath)
    val gguf = selection.shared?.takeIf { isGenieX && hasModel }
    val hasProjector = gguf?.projectorFile() != null
    var pendingImport by remember { mutableStateOf<PendingModelImport?>(null) }
    var activeImport by remember { mutableStateOf<PendingModelImport?>(null) }
    var importJob by remember { mutableStateOf<Job?>(null) }
    var importedBytes by remember { mutableLongStateOf(0L) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var showClear by remember { mutableStateOf(false) }
    var showRegistered by remember { mutableStateOf(false) }
    var deleteModel by remember { mutableStateOf<GenieXModel?>(null) }

    fun runModelAction(action: suspend () -> Unit): Job = scope.launch {
        busy = true
        message = null
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            message = failure.localizedMessage?.take(180) ?: "モデルの登録に失敗しました"
        } finally {
            busy = false
        }
    }

    fun queueImport(uris: List<Uri>, projectorFor: GenieXModel? = null) {
        if (uris.isEmpty()) return
        runModelAction {
            val documents = readLocalModelDocuments(context, uris)
            if (isGenieX) {
                require(documents.all { isGgufModelName(it.name) }) { "GenieX には .gguf ファイルを選択してください" }
            } else {
                require(documents.all { isLiteRtModelName(it.name) }) { "LiteRT-LM には .litertlm ファイルを選択してください" }
            }
            val available = LocalModelImport.availableBytes(context)
            pendingImport = PendingModelImport(documents, available, projectorFor)
        }
    }

    val bodyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) queueImport(listOf(uri))
    }
    val pairPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            if (uris.size == 2) queueImport(uris) else message = "モデル本体と mmproj を1つずつ選択してください"
        }
    }
    val projectorPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && gguf != null) queueImport(listOf(uri), gguf)
    }
    val borderColor by animateColorAsState(
        targetValue = if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.40f)
            else MaterialTheme.colorScheme.outlineVariant,
        animationSpec = tween(durationMillis = 180),
        label = "localModelCardBorderColorPulse",
    )
    val borderWidth by animateDpAsState(
        targetValue = if (highlighted) 2.dp else 1.dp,
        animationSpec = tween(durationMillis = 180),
        label = "localModelCardBorderWidthPulse",
    )

    Card(
        modifier = Modifier.fillMaxWidth().heightIn(min = LocalModelCardLayoutContract.minHeightDp.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = BorderStroke(borderWidth, borderColor),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(slot.title, style = MaterialTheme.typography.titleMedium)
                    Text(slot.description, style = MaterialTheme.typography.bodySmall)
                    Text(
                        if (isGenieX) "モデル本体（GGUF）" else "モデル本体（LiteRT-LM）",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(
                        if (hasDifferentLegacyModels) "旧設定のモデルを使用中"
                        else localModelSlotStatusLabel(displayName.takeIf { hasModel }),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (displayName != null && !hasModel) {
                        Text("登録したファイルが見つかりません。選び直してください。", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Column(horizontalAlignment = Alignment.End) {
                    Button(onClick = { bodyPicker.launch(arrayOf("*/*")) }, enabled = !busy) {
                        Text(localModelSlotActionLabel(hasModel))
                    }
                    Box(modifier = Modifier.height(48.dp)) {
                        if (filePath != null || hasDifferentLegacyModels) {
                            TextButton(onClick = { showClear = true }, enabled = !busy) { Text("解除") }
                        }
                    }
                }
            }
            localModelCompatibilityWarning(slot, displayName)?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (hasDifferentLegacyModels) {
                Text("共用するモデルを登録済みの GGUF から1つ選択してください。", style = MaterialTheme.typography.bodySmall)
            }
            if (gguf != null) {
                Text(gguf.inputSummary(), style = MaterialTheme.typography.bodySmall)
                Text("画像・音声用ファイル（mmproj）", style = MaterialTheme.typography.labelMedium)
                Text(
                    if (hasProjector) gguf.projectorName.orEmpty() else "未登録",
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Row {
                    TextButton(onClick = { projectorPicker.launch(arrayOf("*/*")) }, enabled = !busy) {
                        Text(if (hasProjector) "mmproj を変更" else "mmproj を選択")
                    }
                    if (gguf.projectorName != null) {
                        TextButton(
                            onClick = { runModelAction { LocalModelImport.removeProjector(prefs, gguf) } },
                            enabled = !busy,
                        ) { Text("解除") }
                    }
                }
            }
            if (isGenieX) {
                TextButton(onClick = { pairPicker.launch(arrayOf("*/*")) }, enabled = !busy) {
                    Text("GGUF と mmproj をまとめて登録")
                }
                if (registered.isNotEmpty()) {
                    TextButton(onClick = { showRegistered = true }, enabled = !busy) { Text("登録済みの GGUF") }
                }
            }
            activeImport?.let { current ->
                val size = Formatter.formatFileSize(context, importedBytes)
                val total = current.totalBytes
                Text(
                    if (total == null) "$size 読み込み済み" else "$size ／ " + Formatter.formatFileSize(context, total),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (total == null || importedBytes >= total) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(
                        progress = { (importedBytes.toDouble() / total).coerceIn(0.0, 1.0).toFloat() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                TextButton(onClick = { importJob?.cancel() }) { Text("キャンセル") }
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }

    pendingImport?.let { pending ->
        val bytes = pending.totalBytes
        val enoughSpace = bytes == null || bytes <= pending.availableBytes
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            title = { Text("ファイルを登録") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    pending.documents.forEach { Text(it.name) }
                    Text("必要な容量 " + (bytes?.let { Formatter.formatFileSize(context, it) } ?: "取得できません"))
                    Text("端末の空き容量 " + Formatter.formatFileSize(context, pending.availableBytes))
                    if (!enoughSpace) Text("空き容量が不足しています。", color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(
                    enabled = enoughSpace && !busy,
                    onClick = {
                        pendingImport = null
                        activeImport = pending
                        importedBytes = 0
                        importJob = runModelAction {
                            try {
                                LocalModelImport.register(context, prefs, slot, pending.documents, pending.projectorFor) { bytes ->
                                    withContext(Dispatchers.Main.immediate) { importedBytes = bytes }
                                }
                            } finally {
                                activeImport = null
                            }
                        }
                    },
                ) { Text("登録") }
            },
            dismissButton = { TextButton(onClick = { pendingImport = null }) { Text("キャンセル") } },
        )
    }
    if (showClear) {
        AlertDialog(
            onDismissRequest = { showClear = false },
            title = { Text("モデルの選択を解除") },
            text = {
                Text(
                    if (hasDifferentLegacyModels) selectedGenieXModels.joinToString("\n") { it.displayName }
                    else displayName.orEmpty(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showClear = false
                    runModelAction { LocalModelImport.clear(context, prefs, slot) }
                }) { Text("解除") }
            },
            dismissButton = { TextButton(onClick = { showClear = false }) { Text("キャンセル") } },
        )
    }
    if (showRegistered) {
        AlertDialog(
            onDismissRequest = { showRegistered = false },
            title = { Text("登録済みの GGUF") },
            text = {
                Column(modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    registered.values.sortedBy { it.displayName }.forEach { model ->
                        Text(model.displayName)
                        Text(
                            model.inputSummary(),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row {
                            TextButton(
                                enabled = model.path != filePath && model.modelFile.isFile,
                                onClick = {
                                    showRegistered = false
                                    runModelAction { LocalModelImport.select(context, prefs, slot, model) }
                                },
                            ) { Text(if (model.path == filePath) "選択中" else "選択") }
                            TextButton(enabled = selectedGenieXModels.none { it.path == model.path }, onClick = {
                                showRegistered = false
                                deleteModel = model
                            }) { Text("削除") }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showRegistered = false }) { Text("閉じる") } },
        )
    }
    deleteModel?.let { model ->
        AlertDialog(
            onDismissRequest = { deleteModel = null },
            title = { Text("登録済みファイルを削除") },
            text = { Text(model.displayName) },
            confirmButton = {
                TextButton(onClick = {
                    deleteModel = null
                    runModelAction { LocalModelImport.deleteGguf(context, prefs, model) }
                }) { Text("削除") }
            },
            dismissButton = { TextButton(onClick = { deleteModel = null }) { Text("キャンセル") } },
        )
    }
}

private fun GenieXModel.inputSummary(): String = buildList {
    add("テキスト")
    if (imageInputSupported) add("画像")
    if (audioInputSupported) add("音声")
}.joinToString("・")

internal fun isValidSavedLocalModelInfo(displayName: String?, filePath: String?): Boolean {
    if (filePath.isNullOrBlank()) return false
    if (!(isLiteRtModelName(displayName) && isLiteRtModelName(filePath) ||
            isGgufModelName(displayName) && isGgufModelName(filePath))) return false
    return File(filePath).let { it.isFile && it.length() > 0L }
}
