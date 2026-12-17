package io.github.ninbyo02.lami.ui.screens.home

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ChatTimerCard(presentation: InlineRemoteControlCardPresentation, timers: ChatTimers?) {
    val id = presentation.metadata.chatTimerId
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var record by remember(id, timers) { mutableStateOf<ChatTimerRecord?>(null) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    var left by remember(id) { mutableLongStateOf(0L) }
    var loaded by remember(id, timers) { mutableStateOf(false) }
    var stopping by remember(id) { mutableStateOf(false) }
    if (id != null && timers != null) {
        val revision by timers.changes.collectAsState()
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(id, timers, revision) {
            runCatching { withContext(Dispatchers.IO) { timers.records().singleOrNull { it.id == id } } }
                .onSuccess { record = it; left = it?.let(timers::remaining) ?: 0; loaded = true }
                .onFailure { error = "タイマーの状態を読み取れませんでした。"; loaded = true }
        }
        LaunchedEffect(record, timers, lifecycle) {
            if (record?.status != ChatTimerStatus.RUNNING) return@LaunchedEffect
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    record?.let {
                        left = timers.remaining(it)
                        if (it.status == ChatTimerStatus.RUNNING && left == 0L)
                            withContext(Dispatchers.IO) { runCatching { timers.dispatch(id) } }
                    }
                    delay(countdownTickDelayMs(left))
                }
            }
        }
    }
    Card(Modifier.fillMaxWidth().testTag("chat-timer-card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(if (presentation.metadata.lightingCancellation) "照明の予約" else if (record?.reminderTitle != null) "リマインダー" else "タイマー",
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            val current = record
            if (id != null && timers != null && !loaded) {
                CircularProgressIndicator()
                Text("状態を確認中")
            } else if (current != null) {
                Text(current.reminderTitle ?: chatTimerDurationLabel(current.durationMs), style = MaterialTheme.typography.titleMedium)
                val state = when (current.status) {
                    ChatTimerStatus.RUNNING -> if (left <= 0) "終了を確認中" else if (current.reminderTitle != null) "登録済み" else "計測中"
                    ChatTimerStatus.FINISHED -> "終了"
                    ChatTimerStatus.CANCELLED, ChatTimerStatus.DISMISSED -> "停止済み"
                    ChatTimerStatus.FAILED -> "通知を確認できませんでした"
                }
                Text(state, modifier = Modifier.testTag("chat-timer-status"))
                if (current.status == ChatTimerStatus.RUNNING) {
                    Text(chatTimerCountdown(left), style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.testTag("chat-timer-remaining"))
                    Text(if (current.reminderTitle != null) "通知予定：${reminderTimeLabel(current.deadlineEpochMs)}" else "終了予定：${android.text.format.DateFormat.format("M/d HH:mm:ss", current.deadlineEpochMs)}",
                        style = MaterialTheme.typography.bodySmall)
                } else if (current.detail.isNotBlank()) Text(current.detail)
                if (current.status in listOf(ChatTimerStatus.RUNNING, ChatTimerStatus.FINISHED)) {
                    TextButton(enabled = !stopping, modifier = Modifier.testTag("chat-timer-stop"), onClick = {
                        stopping = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { runCatching { timers?.stop(current.id) == true } }
                            if (result.getOrDefault(false).not()) error = "停止できませんでした。もう一度お試しください。"
                            stopping = false
                        }
                    }) { Text(if (current.status == ChatTimerStatus.RUNNING) "停止" else "通知を閉じる") }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (presentation.showProgress) CircularProgressIndicator()
                    Text(presentation.metadata.status, style = MaterialTheme.typography.titleMedium)
                }
                Text(if (id != null && loaded) "このタイマーの記録はありません。" else presentation.message,
                    modifier = Modifier.testTag("chat-timer-message"))
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (presentation.metadata.status == TIMER_NOTIFICATION_PERMISSION) {
                TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                }) { Text("通知の設定を開く") }
            }
            if (presentation.metadata.status == TIMER_ALARM_PERMISSION) {
                TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")))
                }) { Text("アラームの許可を開く") }
            }
        }
    }
}
