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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.asr.platform.haas.LamiHaasAsr
import io.github.ninbyo02.lami.tts.supportsLiveEarlyPlayback
import kotlinx.coroutines.launch

@Composable
internal fun LiveConversationSettingsSection(preferences: SettingsPreferences) {
    val context = LocalContext.current
    val haas = remember(context) { LiveHaasAsrPreference(context) }
    val haasEnabled by haas.enabled.collectAsState(initial = false)
    val haasSupported = remember(context) { LamiHaasAsr.supported(context) }
    val haasInstalled = remember(context) { LamiHaasAsr.installed(context) }
    val comparison = remember(context) { LiveTurnComparisonPreferences(context) }
    val replyPreparation = remember(context) { LiveReplyPreparationPreference(context) }
    val prepareReply by replyPreparation.enabled.collectAsState(initial = false)
    val microphone by preferences.liveConversationMicPreferenceFlow.collectAsState(
        initial = LiveConversationMicPreference.AUTO,
    )
    val readAloud by preferences.liveConversationReadAloudFlow.collectAsState(initial = true)
    val earlyPlayback by preferences.liveConversationEarlyPlaybackFlow.collectAsState(initial = false)
    val backchannel by preferences.liveConversationBackchannelFlow.collectAsState(initial = true)
    val requireAddress by preferences.liveConversationRequireAddressFlow.collectAsState(initial = false)
    val followUp by preferences.liveConversationFollowUpFlow.collectAsState(initial = false)
    val latency by preferences.liveConversationLatencyFlow.collectAsState(initial = false)
    val turnComparison by comparison.enabled.collectAsState(initial = false)
    val smartTurnWaiting by comparison.smartTurnWaiting.collectAsState(initial = true)
    val smartTurnEarlyEnd by comparison.smartTurnEarlyEnd.collectAsState(initial = false)
    val camera by preferences.liveConversationCameraFlow.collectAsState(initial = false)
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
            if (haasSupported) {
                SettingsToggleRowItem(
                    headline = "Haas-ja-v1.0で聞き取る（試験）",
                    supporting = if (haasInstalled) "発話が終わると日本語を端末内で文字起こしします。"
                        else "試験用のHaasモデルを配置すると使えます。",
                    leadingIcon = null,
                    checked = haasEnabled && haasInstalled,
                    enabled = haasInstalled,
                    modifier = Modifier.testTag("live-conversation-haas-asr"),
                    onCheckedChange = { checked -> scope.launch { haas.setEnabled(checked) } },
                )
            }
            SettingsToggleRowItem(
                headline = "開始時にカメラを使う",
                supporting = "オフなら音声のみで開始します。会話中は声やボタンで切り替えられます。",
                leadingIcon = null,
                checked = camera,
                enabled = true,
                modifier = Modifier.testTag("live-conversation-camera"),
                onCheckedChange = { checked -> scope.launch { preferences.setLiveConversationCamera(checked) } },
            )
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
                headline = "うなずきと相槌",
                supporting = "話の区切りで内容に合う短い相槌を返します。音声は読み上げがオンのときに使います。",
                leadingIcon = null,
                checked = backchannel,
                enabled = true,
                modifier = Modifier.testTag("live-conversation-backchannel"),
                onCheckedChange = { checked ->
                    scope.launch { preferences.setLiveConversationBackchannel(checked) }
                },
            )
            SettingsToggleRowItem(
                headline = "呼びかけて会話",
                supporting = "「ラミィ」と呼びかけてから話します。テレビのある場所向け。",
                leadingIcon = null,
                checked = requireAddress,
                enabled = true,
                modifier = Modifier.testTag("live-conversation-require-address"),
                onCheckedChange = { checked ->
                    scope.launch { preferences.setLiveConversationRequireAddress(checked) }
                },
            )
            if (requireAddress) {
                SettingsToggleRowItem(
                    headline = "呼びかけのあとも会話を続ける",
                    supporting = "返答後8秒間は同じ方が「もう少し短く」などで続けられます。声の照合は会話中だけ端末内で行います。",
                    leadingIcon = null,
                    checked = followUp,
                    enabled = true,
                    modifier = Modifier.testTag("live-conversation-follow-up"),
                    onCheckedChange = { checked -> scope.launch { preferences.setLiveConversationFollowUp(checked) } },
                )
            }
            SettingsToggleRowItem(
                headline = "先行読み上げ（試験）",
                supporting = "対応するQwen3-TTS・Supertonic音声で、返答の生成中から読み上げます。",
                leadingIcon = null,
                checked = earlyPlayback,
                enabled = readAloud && supportsLiveEarlyPlayback(voiceModelId),
                modifier = Modifier.testTag("live-conversation-early-playback"),
                onCheckedChange = { checked ->
                    scope.launch { preferences.setLiveConversationEarlyPlayback(checked) }
                },
            )
            SettingsToggleRowItem(
                headline = "返答の先行準備（試験）",
                supporting = "カメラを使わない短い質問で、聞き取り中に端末内のGenieX NPUモデルが返答を書き始めます。",
                leadingIcon = null,
                checked = prepareReply,
                enabled = true,
                modifier = Modifier.testTag("live-conversation-reply-preparation"),
                onCheckedChange = { checked -> scope.launch { replyPreparation.setEnabled(checked) } },
            )
            SettingsToggleRowItem(
                headline = "応答時間を表示",
                supporting = "聞き取り・検索・回答・音声出力の待ち時間を表示します。診断用の音声や文章は保存しません。",
                leadingIcon = null,
                checked = latency,
                enabled = true,
                modifier = Modifier.testTag("live-conversation-latency"),
                onCheckedChange = { checked -> scope.launch { preferences.setLiveConversationLatency(checked) } },
            )
            SettingsToggleRowItem(
                headline = "話の続きを待つ（試験）",
                supporting = "話し終わりが曖昧なときに、端末内で声を分析して少し長く聞きます。",
                leadingIcon = null,
                checked = smartTurnWaiting,
                enabled = true,
                modifier = Modifier.testTag("live-conversation-smart-turn-waiting"),
                onCheckedChange = { checked -> scope.launch { comparison.setSmartTurnWaiting(checked) } },
            )
            SettingsToggleRowItem(
                headline = "明確な質問に早く返す（試験）",
                supporting = "音声だけの会話で、短い質問の終わりが明確なときに聞き取りの待ち時間を短くします。",
                leadingIcon = null,
                checked = smartTurnEarlyEnd,
                enabled = true,
                modifier = Modifier.testTag("live-conversation-smart-turn-early-end"),
                onCheckedChange = { checked -> scope.launch { comparison.setSmartTurnEarlyEnd(checked) } },
            )
            SettingsToggleRowItem(
                headline = "話し終わりの判定を比較（試験）",
                supporting = "Smart Turnを端末内で試し、現行判定との比較をライブ会話に表示します。",
                leadingIcon = null,
                checked = turnComparison,
                enabled = true,
                modifier = Modifier.testTag("live-conversation-turn-comparison"),
                onCheckedChange = { checked -> scope.launch { comparison.setEnabled(checked) } },
            )
        }
    }
}
