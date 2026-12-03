package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.tts.supportsLiveEarlyPlayback
import kotlinx.coroutines.launch

@Composable
internal fun LiveConversationSettingsSection(preferences: SettingsPreferences) {
    val microphone by preferences.liveConversationMicPreferenceFlow.collectAsState(
        initial = LiveConversationMicPreference.AUTO,
    )
    val readAloud by preferences.liveConversationReadAloudFlow.collectAsState(initial = true)
    val earlyPlayback by preferences.liveConversationEarlyPlaybackFlow.collectAsState(initial = false)
    val voiceModelId by preferences.ttsVoiceModelIdFlow.collectAsState(initial = null)
    val scope = rememberCoroutineScope()

    Text(
        text = "ライブ会話",
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
    )
    Card {
        Column {
            Text(
                text = "マイク",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(start = 16.dp, top = 12.dp),
            )
            Column(Modifier.selectableGroup()) {
                for (option in LiveConversationMicPreference.entries) {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("live-conversation-mic-${option.name.lowercase()}")
                            .selectable(selected = microphone == option, role = Role.RadioButton) {
                                scope.launch { preferences.setLiveConversationMicPreference(option) }
                            }
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = microphone == option, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Text(option.displayName, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            SettingsToggleRowItem(
                headline = "ライブ会話の読み上げ",
                supporting = "端末内の音声で回答を読み上げます",
                leadingIcon = null,
                checked = readAloud,
                enabled = true,
                onCheckedChange = { checked ->
                    scope.launch { preferences.setLiveConversationReadAloud(checked) }
                },
            )
            SettingsToggleRowItem(
                headline = "先行読み上げ（試験）",
                supporting = "Qwen3-TTS GPU版・Supertonic NPU版に対応。途中で間が空く場合があります。",
                leadingIcon = null,
                checked = earlyPlayback,
                enabled = readAloud && supportsLiveEarlyPlayback(voiceModelId),
                modifier = Modifier.testTag("live-conversation-early-playback"),
                onCheckedChange = { checked ->
                    scope.launch { preferences.setLiveConversationEarlyPlayback(checked) }
                },
            )
        }
    }
}
