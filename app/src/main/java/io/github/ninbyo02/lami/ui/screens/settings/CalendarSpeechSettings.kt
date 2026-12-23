package io.github.ninbyo02.lami.ui.screens.settings

import android.media.AudioAttributes
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import io.github.ninbyo02.lami.tts.RoutedSpeechOutput
import kotlinx.coroutines.launch

@Composable
internal fun CalendarSpeechSettingsRows(preferences: SettingsPreferences) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val titles by preferences.calendarSpeechTitlesFlow.collectAsState(initial = false)
    val trustedHeadset by preferences.calendarSpeechHeadsetFlow.collectAsState(initial = null)
    var candidate by remember { mutableStateOf<RoutedSpeechOutput?>(null) }
    var unavailable by remember { mutableStateOf(false) }

    SettingsToggleRowItem(
        headline = "スピーカーでも予定の件名を読み上げる",
        supporting = "件名には医療機関名などが含まれる場合があります。OFFのときは日時・件数を案内します。",
        leadingIcon = null,
        checked = titles,
        modifier = Modifier.testTag("calendar-speech-titles"),
        onCheckedChange = { value -> scope.launch { preferences.setCalendarSpeechTitles(value) } },
    )
    SettingsToggleRowItem(
        headline = "指定したイヤホンで予定の詳細を読み上げる",
        supporting = "個人用として登録したイヤホンの出力を確認できたとき、場所・メモも自動で読み上げます。有線・USB機器は再接続やアプリ再起動時に指定し直してください。",
        leadingIcon = null,
        checked = trustedHeadset != null,
        modifier = Modifier.testTag("calendar-speech-headset"),
        onCheckedChange = { enabled ->
            if (enabled) {
                candidate = RoutedSpeechOutput.current(context, AudioAttributes.USAGE_MEDIA)?.takeIf { it.headsetKey != null }
                if (candidate == null) unavailable = true
            } else scope.launch { preferences.setCalendarSpeechHeadset(null) }
        },
    )

    candidate?.let { selected ->
        AlertDialog(
            onDismissRequest = { candidate = null },
            title = { Text("個人用イヤホンの指定") },
            text = { Text("${selected.label}を個人用イヤホン・ヘッドセットとして登録しますか？この機器で予定の件名・場所・メモを自動で読み上げます。") },
            confirmButton = {
                TextButton(onClick = {
                    val current = RoutedSpeechOutput.current(context, AudioAttributes.USAGE_MEDIA)
                    val key = current?.takeIf { it.sameDevice(selected) }?.headsetKey
                    candidate = null
                    if (key == null) unavailable = true else scope.launch { preferences.setCalendarSpeechHeadset(key) }
                }) { Text("登録") }
            },
            dismissButton = { TextButton(onClick = { candidate = null }) { Text("キャンセル") } },
        )
    }
    if (unavailable) AlertDialog(
        onDismissRequest = { unavailable = false },
        title = { Text("音声出力先の確認") },
        text = { Text("個人用イヤホンを接続し、端末の音声出力先として選択してから登録してください。") },
        confirmButton = { TextButton(onClick = { unavailable = false }) { Text("閉じる") } },
    )
}
