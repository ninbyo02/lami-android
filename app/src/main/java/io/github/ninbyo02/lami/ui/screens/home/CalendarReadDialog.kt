package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.skills.calendar.hasCalendarReadPermission

@Composable
internal fun CalendarReadDialog(conversation: CalendarReadingConversation) {
    val context = LocalContext.current
    var launchedId by remember(conversation) { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        val id = launchedId
        launchedId = null
        conversation.permissionResult(id, hasCalendarReadPermission(context))
    }
    val pending = conversation.pending
    LaunchedEffect(pending?.id, pending?.stage) {
        if (pending?.stage == CalendarReadingStage.PERMISSION) {
            launchedId = pending.id
            permission.launch(Manifest.permission.READ_CALENDAR)
        }
    }
    if (!conversation.active) return
    AlertDialog(
        onDismissRequest = { conversation.dismiss() },
        title = { Text("カレンダーの予定を確認") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (pending != null) {
                    CircularProgressIndicator()
                    Text(if (pending.stage == CalendarReadingStage.PERMISSION) "カレンダーの読み取りの許可を確認しています。" else "端末のGoogleカレンダーから予定を読み取っています。")
                }
                conversation.failure?.let { Text(it) }
            }
        },
        confirmButton = { TextButton(onClick = { conversation.dismiss() }) { Text(if (pending != null) "キャンセル" else "閉じる") } },
    )
}
