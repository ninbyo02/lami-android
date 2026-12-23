package io.github.ninbyo02.lami.ui.screens.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.asr.foundation.wake.DEFAULT_WAKE_WORD
import io.github.ninbyo02.lami.assistant.AssistantSystemSettings
import io.github.ninbyo02.lami.assistant.BluetoothAssistStandbyService
import io.github.ninbyo02.lami.assistant.LamiVoiceInteractionService
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun WakeWordSettingsSection() {
    val context = LocalContext.current
    val preferences = remember(context.applicationContext) { SettingsPreferences(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val configuration by preferences.wakeWordConfigurationFlow.collectAsState(initial = null)
    val status by WakeWordStandby.status.collectAsState()
    val backend by WakeWordStandby.backend.collectAsState()
    val bluetoothButtonStandby by BluetoothAssistStandbyService.standbyRunningFlow.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var selected by remember { mutableStateOf(LamiVoiceInteractionService.isSelected(context)) }
    var phrase by remember { mutableStateOf(DEFAULT_WAKE_WORD) }
    var reading by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val assistantSelection = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        selected = LamiVoiceInteractionService.isSelected(context)
    }

    fun requestAssistantSelection() {
        error = null
        if (!AssistantSystemSettings.requestSelection(context) { assistantSelection.launch(it) }) {
            error = "端末の設定から標準アシスタントにLAMIを設定してください。"
        }
    }

    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) selected = LamiVoiceInteractionService.isSelected(context)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(configuration?.phrase, configuration?.reading) {
        configuration?.let {
            phrase = it.phrase
            reading = it.reading
        }
    }

    fun save(enabled: Boolean) {
        val newPhrase = phrase
        val newReading = reading
        saving = true
        error = null
        scope.writePreferenceDurably(
            write = {
                withContext(Dispatchers.Default) {
                    preferences.setWakeWordConfiguration(newPhrase, newReading, enabled)
                }
            },
            onFailure = { error = "呼びかけ語と読みを確認してください。設定を保存できませんでした。" },
            onComplete = { saving = false },
        )
    }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (LamiVoiceInteractionService.hasMicrophonePermission(context)) save(true)
        else error = "呼びかけ待機にはマイクの権限が必要です。"
    }

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("ウェイクワードで起動", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Switch(
                checked = configuration?.enabled == true,
                enabled = configuration != null && !saving,
                modifier = Modifier.testTag("wake-word-enabled"),
                onCheckedChange = { enabled ->
                    if (!enabled) {
                        saving = true
                        scope.writePreferenceDurably(
                            write = { preferences.disableWakeWord() },
                            onFailure = { error = "呼びかけ待機を停止できませんでした。" },
                            onComplete = { saving = false },
                        )
                    } else if (!LamiVoiceInteractionService.isSelected(context)) {
                        requestAssistantSelection()
                    } else if (!LamiVoiceInteractionService.hasMicrophonePermission(context) ||
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
                    } else {
                        save(true)
                    }
                },
            )
        }
        Text(
            when {
                !selected -> "Androidの標準アシスタントにLAMIを設定すると利用できます。"
                configuration?.enabled == true && backend.headset -> "ヘッドセットのマイクで${status.label}（CPU）"
                configuration?.enabled == true -> status.label
                else -> "LAMIの待機中、画面消灯中や他のアプリの使用中に、端末内で呼びかけを検出します。"
            },
            style = MaterialTheme.typography.bodySmall,
        )
        if (configuration?.enabled == true && bluetoothButtonStandby) {
            Text("Bluetoothボタン待機中のウェイクワードには本体マイクを使用します。",
                style = MaterialTheme.typography.bodySmall)
        }
        if (!selected) {
            TextButton(onClick = ::requestAssistantSelection) { Text("標準アシスタントを設定") }
        }
        OutlinedTextField(
            value = phrase,
            onValueChange = { if (it.length <= 64) { phrase = it; reading = "" } },
            label = { Text("呼びかけ語") },
            modifier = Modifier.fillMaxWidth().testTag("wake-word-phrase"),
            singleLine = true,
            enabled = !saving,
        )
        OutlinedTextField(
            value = reading,
            onValueChange = { if (it.length <= 128) reading = it },
            label = { Text("読み（空欄で自動）") },
            modifier = Modifier.fillMaxWidth().testTag("wake-word-reading"),
            singleLine = true,
            enabled = !saving,
        )
        Text("呼びかけを確認すると端末の触覚設定に応じて短く振動します。待機中の音声は端末内で処理し、音声入力・再生やアシスタント処理中は待機を休止します。",
            style = MaterialTheme.typography.bodySmall)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Button(onClick = { save(configuration?.enabled == true) }, enabled = configuration != null && !saving,
            modifier = Modifier.testTag("wake-word-save")) { Text("呼びかけ語を保存") }
        QualcommSvaSettingsSection(configuration, selected)
    }
}
