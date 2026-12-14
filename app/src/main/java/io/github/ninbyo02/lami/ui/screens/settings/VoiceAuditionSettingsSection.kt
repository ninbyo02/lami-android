package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import io.github.ninbyo02.lami.tts.ANDROID_VOICE_MODEL_ID
import io.github.ninbyo02.lami.tts.VoiceAuditionController
import io.github.ninbyo02.lami.tts.SpeechQualityPreviewController

@Composable
private fun rememberReadingPreview(visible: Boolean): SpeechQualityPreviewController {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val preview = remember(context) { SpeechQualityPreviewController(context) }
    DisposableEffect(preview) { onDispose { preview.close() } }
    DisposableEffect(preview, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) preview.stop()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); preview.stop() }
    }
    DisposableEffect(preview, visible) {
        if (!visible) preview.stop()
        onDispose { }
    }
    return preview
}

@Composable
internal fun rememberVoiceAuditionController(): VoiceAuditionController {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val controller = remember(context, scope) { VoiceAuditionController(context, scope) }
    DisposableEffect(controller) {
        onDispose { controller.close() }
    }
    DisposableEffect(controller, lifecycle) {
        controller.setForeground(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> controller.setForeground(true)
                Lifecycle.Event.ON_PAUSE -> controller.setForeground(false)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.setForeground(false)
        }
    }
    return controller
}

@Composable
internal fun VoiceAuditionSettingsSection(
    controller: VoiceAuditionController,
    visible: Boolean,
    appliedModelId: String?,
    onApplyModel: (String) -> Unit,
    enabled: Boolean = true,
) {
    val state by controller.state.collectAsState()
    val readingPreview = rememberReadingPreview(visible && enabled)
    val previewState by readingPreview.state.collectAsState()
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var previewText by rememberSaveable { mutableStateOf("こんにちは。ラミィがお手伝いします。") }
    val appliedModel = state.options.firstOrNull { it.id == appliedModelId }
    val selected = state.options.firstOrNull { it.id == selectedId }
        ?: appliedModel
        ?: state.options.firstOrNull { it.unavailableReason == null }
        ?: state.options.firstOrNull()
    val editable = enabled && !state.refreshing && !state.busy && !state.stopping && !previewState.busy
    val canApply = editable && appliedModelId != null && selected != null && selected.id != appliedModelId &&
        (selected.unavailableReason == null || selected.id == ANDROID_VOICE_MODEL_ID)
    SideEffect {
        if (!visible || !enabled) controller.setVisible(false)
        controller.selectModel(selected?.id)
        if (visible && enabled) controller.setVisible(true)
    }
    DisposableEffect(controller) {
        onDispose { controller.setVisible(false) }
    }

    Card(modifier = Modifier.fillMaxWidth().testTag("voice-audition")) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (visible && enabled) SpeechQualitySettingsSection(appliedModelId, editable && state.preparingOptionId == null, readingPreview)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("音声モデル試聴", style = MaterialTheme.typography.titleMedium)
                TextButton(
                    onClick = controller::refresh,
                    enabled = editable,
                    modifier = Modifier.testTag("voice-audition-refresh"),
                ) { Text("更新") }
            }
            if (appliedModelId != null) {
                val label = appliedModel?.label
                    ?: if (appliedModelId == ANDROID_VOICE_MODEL_ID) "Android 標準TTS" else "保存したモデル（$appliedModelId）"
                Text(
                    "チャットの読み上げ · $label",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("voice-audition-current-model"),
                )
                if (state.options.isNotEmpty() && appliedModelId != ANDROID_VOICE_MODEL_ID &&
                    (appliedModel == null || appliedModel.unavailableReason != null)
                ) {
                    Text(
                        "保存したモデルを利用できない場合は、端末に導入済みの Android オフライン日本語音声を使います。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (state.options.isEmpty()) {
                Text("音声モデルを確認中…", style = MaterialTheme.typography.bodySmall)
            }
            Column(modifier = Modifier.selectableGroup()) {
                for (option in state.options) {
                    val isSelected = option.id == selected?.id
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .testTag("voice-audition-option-${option.id}")
                            .selectable(
                                selected = isSelected,
                                enabled = editable,
                                role = Role.RadioButton,
                                onClick = { selectedId = option.id },
                            )
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected = isSelected, onClick = null, enabled = editable)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(option.label, style = MaterialTheme.typography.bodyLarge)
                            if (option.detail.isNotBlank()) {
                                Text(
                                    option.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            option.unavailableReason?.let { reason ->
                                Text(
                                    reason,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            OutlinedTextField(
                value = previewText,
                onValueChange = { previewText = it },
                label = { Text("試聴する文章") },
                enabled = editable,
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth().testTag("voice-audition-text"),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = { selected?.let { controller.play(it.id, previewText) } },
                    enabled = editable && selected != null && selected.unavailableReason == null && previewText.isNotBlank(),
                    modifier = Modifier.testTag("voice-audition-play"),
                ) { Text("試聴") }
                OutlinedButton(
                    onClick = controller::stop,
                    enabled = state.busy && !state.stopping,
                    modifier = Modifier.testTag("voice-audition-stop"),
                ) { Text("停止") }
            }
            OutlinedButton(
                onClick = { selected?.let { onApplyModel(it.id) } },
                enabled = canApply,
                modifier = Modifier.fillMaxWidth().testTag("voice-audition-apply"),
            ) { Text("チャットの読み上げに適用") }
            val activeLabel = state.options.firstOrNull { it.id == state.activeOptionId }?.label
            val selectedReady = selected != null && state.readyOptionId == selected.id
            val selectedPreparing = selected != null && state.preparingOptionId == selected.id
            if (state.stopping || state.busy || selectedPreparing || selectedReady) {
                Text(
                    when {
                        state.stopping -> "停止処理中…"
                        selectedPreparing -> "音声モデルを準備中…"
                        activeLabel != null -> "$activeLabel で試聴中…"
                        state.busy -> "試聴中…"
                        else -> "試聴できます · 準備 ${state.preparationMs} ms"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("voice-audition-status"),
                )
            }
            state.error?.let { error ->
                Text(
                    error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("voice-audition-error"),
                )
            }
            if (state.comparisonText == previewText.trim() && state.results.isNotEmpty()) {
                HorizontalDivider()
                Text("直近の試聴結果", style = MaterialTheme.typography.titleSmall)
                for (option in state.options) {
                    val result = state.results[option.id] ?: continue
                    Column(modifier = Modifier.testTag("voice-audition-result-${option.id}")) {
                        Text(option.label, style = MaterialTheme.typography.bodyMedium)
                        val metrics = buildList {
                            add("モデル準備 ${result.preparationMs} ms")
                            add("準備後から再生開始まで ${result.firstAudioMs} ms")
                            if (!result.readyAtTap) add("ボタンから再生開始まで ${result.tapToAudioMs} ms")
                            result.synthesisMs?.let { add("合成完了まで $it ms") }
                            add("再生終了まで ${result.totalMs} ms")
                            if (result.audioChunks > 0) add("音声チャンク ${result.audioChunks} 個")
                        }
                        Text(metrics.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
