package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

@Composable
internal fun CalendarSpeechConfirmationDialog(
    request: CalendarSpeechConfirmation,
    onApprove: () -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("予定の詳細を読み上げる") },
        text = { Text("${request.output.label}から予定の件名・場所・メモを読み上げますか？") },
        confirmButton = { TextButton(onClick = onApprove, modifier = Modifier.testTag("calendar-speech-allow")) { Text("読み上げる") } },
        dismissButton = { TextButton(onClick = onCancel, modifier = Modifier.testTag("calendar-speech-cancel")) { Text("キャンセル") } },
    )
}
