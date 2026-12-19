package io.github.ninbyo02.lami.ui.screens.home

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener

internal enum class InlineRemoteControlPhase { WORKING, QUESTION, COMPLETED, CANCELLED, UNKNOWN, FAILED, INTERRUPTED }

internal data class RemoteControlCardTarget(
    val deviceId: String,
    val deviceName: String,
    val operationLabel: String,
    val source: InfraredTransmitSource? = null,
) {
    val label: String get() = "$deviceName・$operationLabel"
    val sourceLabel: String? get() = when (source) {
        InfraredTransmitSource.PHONE -> "スマホの赤外線"
        InfraredTransmitSource.NATURE_REMO -> "Nature Remo"
        null -> null
    }
}

internal enum class InlineRemoteControlRemoReceipt(
    val applianceDetail: String,
    val status: String = INLINE_REMO_ACCEPTED_STATUS,
    val httpAcceptanceDetail: String = "Nature RemoのHTTP応答を確認しました。赤外線の出力は未確認です。",
) {
    ACCEPTED("家電の受信と状態は未確認です。"),
    TIMER_TOGGLE("家電の受信と、タイマーが設定されたか解除されたかは未確認です。"),
    CHANNEL_SETUP("家電の受信と、設定後のチャンネルは未確認です。"),
    CLOUD_ACCEPTED(
        "Remoの赤外線出力、室内機の受信と状態は未確認です。",
        INLINE_REMO_CLOUD_ACCEPTED_STATUS,
        "Nature Cloud APIのHTTP応答で送信要求の受理を確認しました。",
    );

    fun sendDetails(cloudOperationLabel: String?): String {
        val acceptance = if (this == CLOUD_ACCEPTED && cloudOperationLabel != null) {
            val operation = formatRemoteControlOperationLabel(cloudOperationLabel)
            "Nature Cloud APIのHTTP応答で${operation}の送信要求の受理を確認しました。"
        } else httpAcceptanceDetail
        return acceptance + applianceDetail
    }
}

internal data class InlineRemoteControlCardMetadata(
    val phase: InlineRemoteControlPhase,
    val status: String,
    val writeAttempted: Boolean = false,
    val emitted: Boolean = false,
    val remoReceipt: InlineRemoteControlRemoReceipt? = null,
    val cloudOperationLabel: String? = null,
    val scheduledLightingOffId: String? = null,
    val roomTemperature: Boolean = false,
    val roomHumidity: Boolean = false,
    val currentLocation: Boolean = false,
    val timer: Boolean = false,
    val chatTimerId: String? = null,
    val lightingCancellation: Boolean = false,
    val target: RemoteControlCardTarget? = null,
) {
    val readoutLabel: String? get() = if (currentLocation) "現在地" else roomSensorLabel
    val roomSensorLabel: String? get() = when {
        roomHumidity -> "湿度"
        roomTemperature -> "室温"
        else -> null
    }
}

internal const val INLINE_REMOTE_CONTROL_SOURCE_PREFIX = "lami_remote_control_v1:"
internal const val INLINE_REMO_ACCEPTED_STATUS = "Nature Remoが受理"
internal const val INLINE_REMO_CLOUD_ACCEPTED_STATUS = "Nature APIが受理"
internal const val INLINE_ALARM_PERMISSION_STATUS = "アラームの許可が必要"
private const val LEGACY_REMO_ACCEPTED_STATUS = "Nature Remoが受理（家電は未確認）"
private const val LEGACY_SIGNAL_SENT_STATUS = "送信処理済み（受信未確認）"
private val REMOTE_CONTROL_METADATA_KEYS = setOf("kind", "phase", "status", "writeAttempted", "emitted")
private val REMOTE_CONTROL_OPTIONAL_METADATA_KEYS = setOf("remoReceipt", "cloudOperationLabel", "scheduledLightingOffId", "roomTemperature", "roomHumidity", "currentLocation", "timer", "chatTimerId", "lightingCancellation", "target")
private val SCHEDULE_ID = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")

/** The optional local device ID opens its remote screen. It cannot replay an operation. */
internal fun inlineRemoteControlSourceSummary(metadata: InlineRemoteControlCardMetadata): String {
    require(metadata.status.isNotBlank() && metadata.status.length <= 100)
    return INLINE_REMOTE_CONTROL_SOURCE_PREFIX + JSONObject().put("kind", "remote_control")
        .put("phase", metadata.phase.name).put("status", metadata.status)
        .put("writeAttempted", metadata.writeAttempted).put("emitted", metadata.emitted)
        .apply {
            metadata.remoReceipt?.let { put("remoReceipt", it.name) }
            metadata.cloudOperationLabel?.let { put("cloudOperationLabel", it) }
            metadata.scheduledLightingOffId?.let { put("scheduledLightingOffId", it) }
            if (metadata.roomTemperature) put("roomTemperature", true)
            if (metadata.roomHumidity) put("roomHumidity", true)
            if (metadata.currentLocation) put("currentLocation", true)
            if (metadata.timer) put("timer", true)
            metadata.chatTimerId?.let { put("chatTimerId", it) }
            if (metadata.lightingCancellation) put("lightingCancellation", true)
            metadata.target?.let { target ->
                put("target", JSONObject().put("id", target.deviceId).put("name", target.deviceName.take(100))
                    .put("operation", target.operationLabel.take(100)).put("source", target.source?.name))
            }
        }.toString()
}

internal fun Message.isRemoteControlCard(): Boolean =
    !isSendbyMe && localSourceSummary?.startsWith(INLINE_REMOTE_CONTROL_SOURCE_PREFIX) == true

internal fun Message.remoteControlCardMetadata(): InlineRemoteControlCardMetadata? =
    parseInlineRemoteControlCardMetadata(localSourceSummary)

internal fun parseInlineRemoteControlCardMetadata(source: String?): InlineRemoteControlCardMetadata? = try {
    require(source != null && source.length <= 2_048 && source.startsWith(INLINE_REMOTE_CONTROL_SOURCE_PREFIX))
    val tokenizer = JSONTokener(source.removePrefix(INLINE_REMOTE_CONTROL_SOURCE_PREFIX))
    val value = tokenizer.nextValue()
    require(value is JSONObject && tokenizer.nextClean() == '\u0000')
    require(value.keys().asSequence().toSet() - REMOTE_CONTROL_OPTIONAL_METADATA_KEYS == REMOTE_CONTROL_METADATA_KEYS)
    require(value.get("kind") == "remote_control" && value.get("phase") is String && value.get("status") is String)
    require(value.get("writeAttempted") is Boolean && value.get("emitted") is Boolean)
    val status = value.getString("status").also { require(it.isNotBlank() && it.length <= 100) }
    val phase = InlineRemoteControlPhase.valueOf(value.getString("phase"))
    val writeAttempted = value.getBoolean("writeAttempted")
    val emitted = value.getBoolean("emitted")
    val receipt = if (value.has("remoReceipt")) {
        require(phase == InlineRemoteControlPhase.COMPLETED && writeAttempted && emitted &&
            value.get("remoReceipt") is String)
        InlineRemoteControlRemoReceipt.valueOf(value.getString("remoReceipt")).also { require(status == it.status) }
    } else null
    require(status != INLINE_REMO_CLOUD_ACCEPTED_STATUS || receipt == InlineRemoteControlRemoReceipt.CLOUD_ACCEPTED)
    val cloudOperationLabel = if (value.has("cloudOperationLabel")) {
        require(receipt == InlineRemoteControlRemoReceipt.CLOUD_ACCEPTED)
        (value.get("cloudOperationLabel") as String).also {
            require(cleanRemoteControlReplyLabel(it) == it)
        }
    } else null
    val scheduledLightingOffId = if (value.has("scheduledLightingOffId")) {
        require(!writeAttempted && !emitted && receipt == null)
        (value.get("scheduledLightingOffId") as String).also { require(SCHEDULE_ID.matches(it)) }
    } else null
    val roomTemperature = if (value.has("roomTemperature")) {
        require(value.get("roomTemperature") == true && !writeAttempted && !emitted && receipt == null && scheduledLightingOffId == null)
        true
    } else false
    val roomHumidity = if (value.has("roomHumidity")) {
        require(value.get("roomHumidity") == true && !roomTemperature && !writeAttempted && !emitted && receipt == null && scheduledLightingOffId == null)
        true
    } else false
    val currentLocation = if (value.has("currentLocation")) {
        require(value.get("currentLocation") == true && !roomTemperature && !roomHumidity && !writeAttempted && !emitted && receipt == null && scheduledLightingOffId == null)
        true
    } else false
    val timer = if (value.has("timer")) {
        require(value.get("timer") == true && !roomTemperature && !roomHumidity && !currentLocation &&
            !writeAttempted && !emitted && receipt == null && scheduledLightingOffId == null)
        true
    } else false
    val chatTimerId = if (value.has("chatTimerId")) {
        require(timer)
        (value.get("chatTimerId") as String).also { require(SCHEDULE_ID.matches(it)) }
    } else null
    val lightingCancellation = if (value.has("lightingCancellation")) {
        require(value.get("lightingCancellation") == true && !roomTemperature && !roomHumidity && !currentLocation &&
            !writeAttempted && !emitted && receipt == null && chatTimerId == null && (timer || scheduledLightingOffId != null))
        true
    } else false
    val target = if (value.has("target")) {
        val targetJson = value.getJSONObject("target")
        require(targetJson.keys().asSequence().all { it in setOf("id", "name", "operation", "source") })
        val deviceId = (targetJson.get("id") as String).also { require(it.isNotBlank() && it.length <= 200 && it.none(Char::isISOControl)) }
        val name = (targetJson.get("name") as String).also { require(it.isNotBlank() && it.length <= 100) }
        val operation = (targetJson.get("operation") as String).also { require(it.isNotBlank() && it.length <= 100) }
        val source = targetJson.optString("source").takeIf { it.isNotBlank() }?.let(InfraredTransmitSource::valueOf)
        RemoteControlCardTarget(deviceId, name, operation, source)
    } else null
    InlineRemoteControlCardMetadata(phase, status, writeAttempted, emitted, receipt, cloudOperationLabel, scheduledLightingOffId, roomTemperature, roomHumidity, currentLocation, timer, chatTimerId, lightingCancellation, target)
} catch (_: Exception) { null }

internal data class InlineRemoteControlCardPresentation(
    val metadata: InlineRemoteControlCardMetadata,
    val message: String,
    val canCancel: Boolean,
    val showProgress: Boolean,
    val sendDetails: String? = null,
) {
    val locationMapQuery: String?
        get() = if (metadata.currentLocation && metadata.phase == InlineRemoteControlPhase.COMPLETED) {
            currentLocationMapQuery(message)
        } else null
}

/** Restoring a historical WORKING row can only display an interruption; it never resumes work. */
internal fun inlineRemoteControlCardPresentation(message: Message, state: InlineRemoteControlState): InlineRemoteControlCardPresentation {
    val current = state.busy && state.currentMessageId == message.messageID
    val metadata = (if (current) state.card else null) ?: message.remoteControlCardMetadata()
    if (metadata == null || (!current && metadata.phase == InlineRemoteControlPhase.WORKING)) {
        if (metadata?.lightingCancellation == true) return InlineRemoteControlCardPresentation(
            metadata.copy(phase = InlineRemoteControlPhase.INTERRUPTED, status = "取り消し結果を確認"),
            "予約の取り消し結果を確認できません。元の予約カードまたは『照明の残り時間は』で状態を確認してください。",
            canCancel = false, showProgress = false)
        if (metadata?.timer == true) return InlineRemoteControlCardPresentation(
            metadata.copy(phase = InlineRemoteControlPhase.INTERRUPTED, status = "登録結果を確認"),
            "タイマーの登録結果を確認できません。「タイマーの残り時間は」で状態を確認してください。", canCancel = false, showProgress = false)
        if (metadata?.readoutLabel != null) return InlineRemoteControlCardPresentation(
            metadata.copy(phase = InlineRemoteControlPhase.INTERRUPTED, status = "取得を中断"),
            "この${metadata.readoutLabel}の取得は中断されました。もう一度${metadata.readoutLabel}を尋ねてください。", canCancel = false, showProgress = false)
        return InlineRemoteControlCardPresentation(
            InlineRemoteControlCardMetadata(InlineRemoteControlPhase.INTERRUPTED, "中断・送信結果未確認",
                metadata?.writeAttempted ?: false, metadata?.emitted ?: false),
            "この操作は中断されています。送信の有無を確定できません。家電の反応を確認してください。自動では再送しません。",
            canCancel = false, showProgress = false,
        )
    }
    val body = if (current) state.message ?: message.message else message.message
    if (metadata.phase == InlineRemoteControlPhase.COMPLETED && metadata.emitted) {
        val remoReceipt = metadata.remoReceipt ?: if (metadata.status == LEGACY_REMO_ACCEPTED_STATUS)
            historicalRemoReceipt(body) else null
        val status = when {
            remoReceipt != null -> remoReceipt.status
            metadata.status == LEGACY_SIGNAL_SENT_STATUS -> "送信処理済み"
            else -> metadata.status
        }
        return InlineRemoteControlCardPresentation(
            metadata.copy(status = status),
            when (remoReceipt) {
                null -> historicalSignalChatText(body)
                InlineRemoteControlRemoReceipt.CLOUD_ACCEPTED -> body
                else -> successfulRemoChatText(body)
            },
            canCancel = false,
            showProgress = false,
            sendDetails = remoReceipt?.sendDetails(metadata.cloudOperationLabel)
                ?: "選択した送信元から赤外線信号を送る処理は完了しました。家電の受信と状態は未確認です。",
        )
    }
    val visibleBody = if (metadata.phase == InlineRemoteControlPhase.UNKNOWN && metadata.emitted) {
        val firstLine = body.substringBefore('\n')
        if ("家電の反応を確認" in firstLine) {
            firstLine + body.substring(firstLine.length).removePrefix("\n家電の反応を確認してください。")
        } else body
    } else body
    return InlineRemoteControlCardPresentation(metadata, visibleBody,
        canCancel = current && state.active && metadata.phase == InlineRemoteControlPhase.WORKING,
        showProgress = current && state.active && metadata.phase == InlineRemoteControlPhase.WORKING)
}

/** Earlier chat rows stored the API receipt and its generic follow-up together with specific warnings. */
private fun historicalSignalChatText(message: String): String {
    val firstLine = message.substringBefore('\n')
    val rest = message.substring(firstLine.length)
    return when (firstLine) {
        "操作の信号を送りました。家電の反応は確認できていません。" -> "操作の信号を送りました。" + rest
        "送信処理が完了しました。家電の反応は未確認です。",
        "設定一式の送信処理が完了しました。家電の反応は未確認です。" ->
            firstLine.removeSuffix("家電の反応は未確認です。") + rest.removePrefix("\n家電の反応を確認してください。")
        else -> message
    }
}

@Composable
internal fun InlineRemoteControlCard(
    message: Message,
    state: InlineRemoteControlState,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    scheduledLightingOff: ScheduledLightingOff? = null,
    chatTimers: ChatTimers? = null,
) {
    val scheduleId = message.remoteControlCardMetadata()?.scheduledLightingOffId
    if (scheduleId != null && scheduledLightingOff != null) {
        ScheduledLightingOffCard(scheduleId, scheduledLightingOff, modifier)
        return
    }
    val presentation = inlineRemoteControlCardPresentation(message, state)
    val target = presentation.metadata.target
    if (presentation.metadata.timer) {
        Box(modifier.testTag("inline-remote-control-card")) { ChatTimerCard(presentation, chatTimers) }
        return
    }
    if (presentation.sendDetails != null) {
        var showDetails by remember(message.messageID) { mutableStateOf(false) }
        val clipboard = LocalClipboardManager.current
        Column(modifier.fillMaxWidth().testTag("inline-remote-control-card")) {
            Box(Modifier.testTag("inline-remote-control-reply")) {
                Box(Modifier.testTag("inline-remote-control-message")) {
                    PlainAssistantMessage(
                        message = presentation.message,
                        contentPadding = PaddingValues(vertical = 6.dp),
                        createdAtEpochMs = message.createdAtEpochMs,
                        showMessageActions = true,
                        onCopyAllClick = { clipboard.setText(AnnotatedString(presentation.message)) },
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(presentation.metadata.status,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f).testTag("inline-remote-control-status"))
                TextButton(onClick = { showDetails = !showDetails },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("inline-remote-control-details")) {
                    Text(if (showDetails) "閉じる" else "送信の詳細")
                }
            }
            if (showDetails) Text(
                presentation.sendDetails,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("inline-remote-control-detail-text"),
            )
            target?.let { RemoteControlOpenButton(it) }
        }
        return
    }
    Card(modifier.fillMaxWidth().testTag("inline-remote-control-card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(if (presentation.metadata.currentLocation) "Androidの現在地" else presentation.metadata.roomSensorLabel?.let { "Nature Remoの${it}" } ?: "家電操作",
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            target?.let {
                Text(it.label, style = MaterialTheme.typography.titleMedium)
                it.sourceLabel?.let { source ->
                    Text(source, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (presentation.showProgress) CircularProgressIndicator(Modifier.size(18.dp).testTag("inline-remote-control-progress"), strokeWidth = 2.dp)
                Text(presentation.metadata.status, style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.testTag("inline-remote-control-status"))
            }
            Text(presentation.message, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("inline-remote-control-message"))
            presentation.locationMapQuery?.let { CurrentLocationMapAction(it) }
            if (presentation.metadata.status == INLINE_ALARM_PERMISSION_STATUS) {
                val context = LocalContext.current
                TextButton(onClick = {
                    val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
                    runCatching { context.startActivity(intent) }
                }) { Text("アラームの許可を開く") }
            }
            if (presentation.metadata.currentLocation && presentation.metadata.status in setOf(LOCATION_PERMISSION_NEEDED, LOCATION_DISABLED)) {
                val context = LocalContext.current
                TextButton(onClick = {
                    val intent = if (presentation.metadata.status == LOCATION_DISABLED) Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                    runCatching { context.startActivity(intent) }
                }) { Text(if (presentation.metadata.status == LOCATION_DISABLED) "位置情報の設定を開く" else "アプリの権限を開く") }
            }
            if (presentation.canCancel) TextButton(onClick = onCancel,
                modifier = Modifier.heightIn(min = 48.dp).testTag("inline-remote-control-cancel")) { Text("中止") }
            if (!presentation.showProgress) target?.let { RemoteControlOpenButton(it) }
        }
    }
}

@Composable
internal fun RemoteControlOpenButton(target: RemoteControlCardTarget, beforeOpen: () -> Unit = {}) {
    val context = LocalContext.current
    TextButton(
        onClick = {
            beforeOpen()
            context.startActivity(LamiInfraredRemotesActivity.operationIntent(context, deviceId = target.deviceId))
        },
        modifier = Modifier.heightIn(min = 48.dp).testTag("open-result-remote"),
    ) { Text("${target.deviceName}のリモコンを開く") }
}

internal fun formatScheduledLightingOffTime(epochMs: Long): String = DateFormat.format("M/d HH:mm", epochMs).toString()

@Composable
private fun ScheduledLightingOffCard(id: String, scheduler: ScheduledLightingOff, modifier: Modifier) {
    val generation by scheduler.changes.collectAsState()
    val scope = rememberCoroutineScope()
    var record by remember(id) { mutableStateOf<ScheduledLightingOffRecord?>(null) }
    var loading by remember(id) { mutableStateOf(true) }
    var cancelling by remember(id) { mutableStateOf(false) }
    var cancelFailed by remember(id) { mutableStateOf(false) }
    var left by remember(id) { mutableLongStateOf(0L) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(id, scheduler, generation, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                record = withContext(Dispatchers.IO) { runCatching { scheduler.records().firstOrNull { it.id == id } }.getOrNull() }
                left = record?.let(scheduler::remaining) ?: 0L
                loading = false
                if (record?.status !in listOf(ScheduledLightingOffStatus.SCHEDULED, ScheduledLightingOffStatus.SENDING)) break
                // Reading a countdown must never trigger the lighting signal, including at zero.
                delay(countdownTickDelayMs(left))
            } while (isActive)
        }
    }
    val item = record
    val title = when (item?.status) {
        ScheduledLightingOffStatus.SCHEDULED -> if (left > 0) "予約済み" else "予定時刻・送信待ち"
        ScheduledLightingOffStatus.SENDING -> "送信中"
        ScheduledLightingOffStatus.ACCEPTED -> "Nature Remoが受理"
        ScheduledLightingOffStatus.CANCELLED -> "予約を取り消しました"
        ScheduledLightingOffStatus.FAILED -> "未送信"
        ScheduledLightingOffStatus.UNKNOWN -> "送信結果未確認"
        null -> if (loading) "予約を確認中" else "予約を確認できません"
    }
    Card(modifier.fillMaxWidth().testTag("scheduled-lighting-off-card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("照明の${item?.operation?.label ?: "操作"}予約", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            Text(title, style = MaterialTheme.typography.titleMedium)
            item?.let {
                Text("${it.deviceName}・${formatScheduledLightingOffTime(scheduler.displayDeadline(it))}")
                if (it.status == ScheduledLightingOffStatus.SCHEDULED) {
                    Text("残り ${chatTimerCountdown(left)}", style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.testTag("scheduled-lighting-off-remaining"))
                }
                it.detail.takeIf(String::isNotBlank)?.let { detail -> Text(detail, style = MaterialTheme.typography.bodyMedium) }
            }
            if (cancelFailed) Text("取り消し結果を確認できませんでした。", style = MaterialTheme.typography.bodyMedium)
            if (item?.status == ScheduledLightingOffStatus.SCHEDULED) TextButton(
                enabled = !cancelling,
                onClick = {
                    cancelling = true
                    scope.launch {
                        cancelFailed = withContext(Dispatchers.IO) { !runCatching { scheduler.cancel(id) }.getOrDefault(false) }
                        cancelling = false
                    }
                },
                modifier = Modifier.heightIn(min = 48.dp).testTag("scheduled-lighting-off-cancel"),
            ) { Text("予約を取り消す") }
        }
    }
}
