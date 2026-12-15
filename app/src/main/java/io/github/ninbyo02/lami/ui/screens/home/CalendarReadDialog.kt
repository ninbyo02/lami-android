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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.skills.calendar.hasCalendarReadPermission
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun CalendarReadPermissionEffect(conversation: CalendarReadingConversation) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var launchedId by remember(conversation) { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        launchedId?.let { id ->
            scope.launch {
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
                conversation.permissionResult(id, hasCalendarReadPermission(context))
                if (launchedId == id) launchedId = null
            }
        }
    }
    val pending = conversation.pending
    LaunchedEffect(pending?.id, pending?.stage, launchedId) {
        if (pending?.stage == CalendarReadingStage.PERMISSION && launchedId == null) {
            launchedId = pending.id
            permission.launch(Manifest.permission.READ_CALENDAR)
        }
    }
}

@Composable
internal fun CalendarReadDialog(conversation: CalendarReadingConversation) {
    CalendarReadPermissionEffect(conversation)
    val pending = conversation.pending
    if (!conversation.active) return
    val submittingTask = pending?.stage == CalendarReadingStage.SUBMITTING_TASK
    AlertDialog(
        onDismissRequest = { if (!submittingTask) conversation.dismiss() },
        title = { Text("カレンダーの予定を確認") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (pending != null) {
                    CircularProgressIndicator()
                    Text(when (pending.stage) {
                        CalendarReadingStage.SUBMITTING_TASK -> "予定の照会をタスクに登録しています。"
                        CalendarReadingStage.PERMISSION -> "カレンダーの読み取りの許可を確認しています。"
                        else -> "端末のGoogleカレンダーから予定を読み取っています。"
                    })
                }
                conversation.failure?.let { Text(it) }
            }
        },
        confirmButton = {
            if (!submittingTask) TextButton(onClick = { conversation.dismiss() }) {
                Text(if (pending != null) "キャンセル" else "閉じる")
            }
        },
    )
}
