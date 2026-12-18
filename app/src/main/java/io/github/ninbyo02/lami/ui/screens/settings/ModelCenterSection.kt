package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.models.ModelCenterCatalog
import io.github.ninbyo02.lami.models.ModelCenterDevice
import io.github.ninbyo02.lami.models.ModelCenterRecommendation
import io.github.ninbyo02.lami.models.ModelCandidateStatus
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ModelCenterSection(controller: ModelCenterController, prefs: SettingsPreferences, onServerSettings: () -> Unit) {
    val state by controller.state.collectAsState()
    val registry by prefs.genieXModelsFlow.collectAsState(initial = null)
    val registered = registry.orEmpty()
    val routing by prefs.localModelRoutingSettingsFlow.collectAsState(initial = null)
    val seen by prefs.modelCenterSetupSeenFlow.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    var setup by rememberSaveable { mutableStateOf(false) }
    var offered by rememberSaveable { mutableStateOf(false) }
    fun closeSetup() {
        setup = false
        offered = true
        scope.launch { runCatching { prefs.markModelCenterSetupSeen() } }
    }
    LaunchedEffect(seen, routing, registry, state.running) {
        val current = routing
        if (!state.running && !offered && seen == false && current != null && registry != null &&
            current.inferenceTarget == InferenceTarget.LOCAL && !current.genieX.hasSelection &&
            current.npuModelPath == null && current.genericModelPath == null && registered.isEmpty()) {
            offered = true
            setup = true
        }
    }
    var selectedId by rememberSaveable { mutableStateOf(ModelCenterCatalog.packages.first().id) }
    var projector by rememberSaveable { mutableStateOf(false) }
    var unmeteredOnly by rememberSaveable { mutableStateOf(true) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    var showInventory by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.activeModelId, state.activeWithProjector, state.activeUnmeteredOnly) {
        state.activeModelId?.takeIf { id -> ModelCenterCatalog.packages.any { it.id == id } }?.let { selectedId = it }
        state.activeWithProjector?.let { projector = it }
        state.activeUnmeteredOnly?.let { unmeteredOnly = it }
    }
    val model = ModelCenterCatalog.packages.firstOrNull { it.id == selectedId } ?: ModelCenterCatalog.packages.first()
    val entry = registered.values.firstOrNull { it.modelFile.nameWithoutExtension == model.body.sha256 }
    var snapshot by remember { mutableStateOf<Pair<ModelCenterDevice, Map<String, Long>>?>(null) }
    LaunchedEffect(state.running) {
        if (!state.running) snapshot = withContext(Dispatchers.IO) { runCatching { controller.deviceSnapshot() }.getOrNull() }
    }
    val assessment = snapshot?.let { (device, present) -> ModelCenterRecommendation.assess(device, model, projector, present) }
    val total = model.files(projector).sumOf { it.bytes }
    val uriHandler = LocalUriHandler.current
    Card(Modifier.fillMaxWidth().testTag("model-center")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("モデルセンター", style = MaterialTheme.typography.titleMedium)
            Text("会話モデルの取得・登録", style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { showInventory = true }) { Text("保存済みモデル・容量を管理") }
            OutlinedButton(onClick = { setup = true }, enabled = !state.running) { Text("かんたんセットアップ") }
            snapshot?.first?.let { device ->
                Text("端末 SoC：${device.soc} · 搭載RAM（OS表示）${formatModelCenterSize(device.totalRamBytes)}", style = MaterialTheme.typography.bodySmall)
                Text("ランタイム検出：CPU ${if (device.cpuRuntime) "あり" else "なし"} / GPU ${if (device.gpuRuntime) "あり" else "なし"} / NPU ${if (device.npuRuntime) "あり" else "なし"}",
                    style = MaterialTheme.typography.bodySmall)
            }
            Text("サーバー推論を使う場合はローカルモデルを取得する必要はありません。",
                style = MaterialTheme.typography.bodySmall)
            ModelCenterCatalog.packages.forEach { candidate ->
                FilterChip(selected = model.id == candidate.id, onClick = { selectedId = candidate.id },
                    enabled = !state.running, label = { Text(candidate.title) },
                    modifier = Modifier.testTag("model-center-option-" + candidate.id))
            }
            Text(if (entry?.modelFile?.isFile == true && entry.modelFile.length() == model.body.bytes)
                "モデル本体は登録済み" else "モデル本体は未登録")
            if (entry?.projectorFile() != null) {
                Text(if (entry.projector?.sha256 == model.projector?.sha256) "対応mmprojは登録済み"
                    else "mmprojが登録されています。既存の割り当てを確認してください。", style = MaterialTheme.typography.bodySmall)
            }
            snapshot?.first?.freeStorageBytes?.let {
                Text("端末の空き容量 " + formatModelCenterSize(it), style = MaterialTheme.typography.bodySmall)
            }
            assessment?.let {
                val hint = when (it.status) {
                    ModelCandidateStatus.CANDIDATE -> "この端末の取得候補（動作未保証）"
                    ModelCandidateStatus.NO_RUNTIME -> "GenieXランタイム未検出。サーバー推論を推奨します。"
                    ModelCandidateStatus.LOW_RAM -> "RAMの余裕が少ないためサーバー推論を推奨します。"
                    ModelCandidateStatus.LOW_STORAGE -> "必要容量と作業領域の確保を推奨します。"
                    ModelCandidateStatus.UNKNOWN -> "端末条件を判定できません。"
                }
                Text(hint, style = MaterialTheme.typography.bodySmall)
                Text("追加取得量（概算）" + formatModelCenterSize(it.additionalBytes), style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = projector, onCheckedChange = { projector = it }, enabled = !state.running)
                Text("対応するmmprojも取得（画像・対応音声入力）")
            }
            Text("mmprojはこのLLM専用の依存ファイルです。合計 ${formatModelCenterSize(total)}",
                style = MaterialTheme.typography.bodySmall)
            Text("検証候補（端末での動作・必要RAMは未保証）。NPUの利用には別途対応するAPKと端末が必要です。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { runCatching { uriHandler.openUri(model.licenseUrl) } }, enabled = !state.running) {
                Text("配布元の利用条件を確認")
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = unmeteredOnly, onCheckedChange = { unmeteredOnly = it }, enabled = !state.running)
                Text("従量制ではない通信のみ利用")
            }
            if (state.running) {
                val progress = state.progress
                if (progress != null) {
                    LinearProgressIndicator(progress = { (progress.received.toDouble() / progress.total).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth())
                    Text("${progress.phase} · ${formatModelCenterSize(progress.received)} / ${formatModelCenterSize(progress.total)}")
                } else LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.activeModelId == "inventory-delete") Text("モデルを削除中…")
                else OutlinedButton(onClick = controller::pause, enabled = !state.stopping) { Text(if (state.stopping) "停止中" else "一時停止") }
            } else {
                Button(onClick = { confirm = true }, modifier = Modifier.testTag("model-center-download")) {
                    Text("取得・登録 / 再開")
                }
                OutlinedButton(onClick = { controller.discard(model) }) { Text("途中ファイルを削除") }
            }
            state.message?.let {
                Text(it, color = if (state.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            }
            Text("取得後も使用中のモデルは変更しません。取得中は設定画面を閉じても継続します。OSやユーザーが停止した場合は同じモデルから再開できます。",
                style = MaterialTheme.typography.bodySmall)
            Text("音声・補助モデルと日本語ASRは下で管理できます。未公開の配布データや実行ライブラリは自動取得しません。",
                style = MaterialTheme.typography.bodySmall)
        }
    }
    if (showInventory) {
        ModelInventoryDialog(controller, prefs, onClose = { showInventory = false })
    }
    if (setup && !state.running && !showInventory) {
        ModelCenterSetupDialog(snapshot, onClose = ::closeSetup, onServer = {
            closeSetup()
            onServerSettings()
        }, onCandidate = { candidate ->
            selectedId = candidate.model.id
            projector = candidate.withProjector
            closeSetup()
            confirm = true
        })
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("モデルを取得しますか？") },
            text = { Text("${model.title}\n合計 ${formatModelCenterSize(total)}（既存検証済みファイルは再利用）\n配布元の利用条件に同意した上で続行してください。") },
            confirmButton = { Button(onClick = { confirm = false; controller.download(model, projector, unmeteredOnly) }) { Text("取得・登録") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("キャンセル") } },
        )
    }
}

internal fun formatModelCenterSize(bytes: Long): String =
    String.format(Locale.JAPAN, "%.2f GB", bytes.toDouble() / 1_000_000_000)
