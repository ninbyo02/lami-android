package io.github.ninbyo02.lami.sesame

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val SESAME_SETUP_HELP_URL = "https://candy-house.github.io/API_document/ja/SesameOS3/webapi"

/** All operations originate in this native panel; opening Settings does not contact SESAME. */
@Composable
internal fun SesamePanel(
    controller: SesameController,
    authenticateUnlock: suspend (SesamePendingAction) -> Boolean,
    initialAction: SesameAction? = null,
    refreshOnOpen: Boolean = false,
    requestedTargetName: String? = null,
    onClose: () -> Unit,
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val uri = LocalUriHandler.current
    var loaded by remember(controller) { mutableStateOf(false) }
    var editing by remember(controller) { mutableStateOf(false) }
    var name by remember(controller) { mutableStateOf("玄関") }
    var deviceId by remember(controller) { mutableStateOf("") }
    // Never restore, prefill, log, or expose these fields outside the configuration call.
    var apiKey by remember(controller) { mutableStateOf("") }
    var secretKey by remember(controller) { mutableStateOf("") }
    var localWorking by remember(controller) { mutableStateOf(false) }
    var localProgress by remember(controller) { mutableStateOf("") }
    var helpMessage by remember(controller) { mutableStateOf<String?>(null) }
    var entryMessage by remember(controller) { mutableStateOf<String?>(null) }
    var removal by remember(controller) { mutableStateOf<SesameRegistration?>(null) }
    var resetUnreadable by remember(controller) { mutableStateOf(false) }
    var nowMs by remember(controller) { mutableLongStateOf(System.currentTimeMillis()) }
    var elapsedMs by remember(controller) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val busy = !loaded || state.busy || localWorking
    val registration = state.registration
    val context = LocalContext.current
    val conversationPreferences = remember(context.applicationContext) { SesameConversationPreferences(context) }
    var skipConversationLockConfirmation by remember(registration?.deviceId, registration?.revision) {
        mutableStateOf(registration?.let(conversationPreferences::skipsLockConfirmation) == true)
    }

    fun clearSecrets() {
        apiKey = ""
        secretKey = ""
        helpMessage = null
    }

    fun close() {
        if (!loaded || localWorking || controller.state.value.busy) return
        controller.state.value.pending?.let { controller.cancelPending(it.id) }
        clearSecrets()
        focus.clearFocus()
        onClose()
    }

    fun work(label: String, operation: suspend () -> Unit) {
        if (!loaded || localWorking || controller.state.value.busy) return
        focus.clearFocus()
        localWorking = true
        localProgress = label
        entryMessage = null
        scope.launch {
            try {
                operation()
            } finally {
                localWorking = false
                localProgress = ""
            }
        }
    }

    LaunchedEffect(controller, initialAction, refreshOnOpen, requestedTargetName) {
        loaded = false
        entryMessage = null
        controller.reload()
        val saved = controller.state.value.registration
        name = saved?.name ?: "玄関"
        deviceId = saved?.deviceId.orEmpty()
        editing = saved == null
        loaded = true
        if (saved != null) {
            if (requestedTargetName != null && saved.name != requestedTargetName) {
                entryMessage = "「$requestedTargetName」として登録された鍵がありません。登録中は「${saved.name}」です。対象を確認して画面から操作を選び直してください。"
                return@LaunchedEffect
            }
            when {
                initialAction != null -> controller.prepare(initialAction)
                refreshOnOpen -> controller.refresh()
            }
        }
    }
    // This clock only updates display freshness and confirmation expiry, never the network.
    LaunchedEffect(controller) {
        while (true) {
            delay(1_000)
            nowMs = System.currentTimeMillis()
            elapsedMs = SystemClock.elapsedRealtime()
        }
    }
    DisposableEffect(controller) {
        onDispose {
            controller.state.value.pending?.let { controller.cancelPending(it.id) }
            clearSecrets()
        }
    }

    AlertDialog(
        onDismissRequest = ::close,
        properties = DialogProperties(
            securePolicy = SecureFlagPolicy.SecureOn,
            dismissOnBackPress = !busy,
            dismissOnClickOutside = !busy,
        ),
        title = { Text(if (editing) "SESAMEの設定" else "SESAME") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (busy) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(
                            sesameProgressLabel(state.phase, localProgress),
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
                entryMessage?.let { SesamePanelMessage(it, isError = true) }
                state.message?.takeIf { it.isNotBlank() }?.let { message ->
                    SesamePanelMessage(
                        message = message,
                        isError = state.phase == SesameOperationPhase.ERROR ||
                            state.phase == SesameOperationPhase.UNKNOWN,
                    )
                }
                if (loaded && editing) {
                    val sameDevice = registration != null &&
                        normalizeSesameDeviceId(deviceId) == registration.deviceId
                    Text(
                        "Wi-Fiモジュール2と連携しているセサミを登録します。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("表示名") },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().testTag("sesame-name"),
                    )
                    OutlinedTextField(
                        value = deviceId,
                        onValueChange = { deviceId = it },
                        label = { Text("セサミ本体のUUID") },
                        singleLine = true,
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.fillMaxWidth().testTag("sesame-device-id"),
                    )
                    Text(
                        "鍵本体のUUIDを使います。Wi-FiモジュールのIDではありません。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text("APIキー") },
                        singleLine = true,
                        enabled = !busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth().testTag("sesame-api-key"),
                    )
                    OutlinedTextField(
                        value = secretKey,
                        onValueChange = { secretKey = it },
                        label = { Text("秘密鍵（任意）") },
                        singleLine = true,
                        enabled = !busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth().testTag("sesame-secret-key"),
                    )
                    Text(
                        when {
                            sameDevice -> "APIキー・秘密鍵の空欄は、登録済みの情報を引き継ぎます。変更する項目だけ入力してください。"
                            registration != null -> "本体を変更する場合はAPIキーを入力し直してください。秘密鍵を省略すると状態確認のみ利用できます。"
                            else -> "APIキーと本体のUUIDで状態を確認できます。施錠・解錠を使うには、本体の秘密鍵も入力してください。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (sameDevice) {
                        Text(
                            if (registration?.canOperate == true) "秘密鍵は登録済みです。"
                            else "秘密鍵は未登録です。現在は状態確認のみ利用できます。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            focus.clearFocus()
                            helpMessage = try {
                                uri.openUri(SESAME_SETUP_HELP_URL)
                                null
                            } catch (_: IllegalArgumentException) {
                                "公式ガイドを開けませんでした。ブラウザーでCANDY HOUSEのWeb API設定ガイドを確認してください。"
                            }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("sesame-setup-help"),
                    ) { Text("設定情報の確認方法（公式）") }
                    helpMessage?.let { SesamePanelMessage(it) }
                    if (registration == null && state.phase == SesameOperationPhase.ERROR) {
                        Text(
                            "保存した設定を読み込めない場合は、解除して登録し直せます。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(
                            enabled = !busy,
                            onClick = {
                                focus.clearFocus()
                                resetUnreadable = true
                            },
                            modifier = Modifier.fillMaxWidth().testTag("sesame-recovery-remove"),
                        ) { Text("保存した設定を解除してやり直す", color = MaterialTheme.colorScheme.error) }
                    }
                } else if (loaded && registration != null) {
                    SesameStatusCard(
                        registration = registration,
                        snapshot = state.snapshot,
                        nowMs = nowMs,
                        uncertain = state.phase == SesameOperationPhase.SENDING ||
                            state.phase == SesameOperationPhase.VERIFYING ||
                            state.phase == SesameOperationPhase.UNKNOWN ||
                            state.phase == SesameOperationPhase.ERROR,
                    )
                    OutlinedButton(
                        onClick = { work("状態を確認しています…") { controller.refresh() } },
                        enabled = !busy && state.pending == null,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sesame-refresh"),
                    ) { Text("状態を更新") }
                    Button(
                        onClick = { work("操作を確認しています…") { controller.prepare(SesameAction.LOCK) } },
                        enabled = !busy && state.pending == null && registration.canOperate,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sesame-lock"),
                    ) { Text("施錠") }
                    OutlinedButton(
                        onClick = { work("操作を確認しています…") { controller.prepare(SesameAction.UNLOCK) } },
                        enabled = !busy && state.pending == null && registration.canOperate,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sesame-unlock"),
                    ) { Text("本人確認して解錠") }
                    if (!registration.canOperate) {
                        Text(
                            "状態確認のみの登録です。設定で秘密鍵を追加すると施錠・解錠を利用できます。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("会話からの施錠の確認を省略", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "対象と操作が明確な依頼で有効です。解錠は毎回、端末で本人確認します。",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(
                            checked = skipConversationLockConfirmation,
                            onCheckedChange = { enabled ->
                                conversationPreferences.setSkipLockConfirmation(registration, enabled)
                                skipConversationLockConfirmation = enabled
                            },
                            enabled = !busy && state.pending == null && registration.canOperate,
                            modifier = Modifier.testTag("sesame-skip-conversation-lock-confirmation"),
                        )
                    }
                    TextButton(
                        onClick = {
                            name = registration.name
                            deviceId = registration.deviceId
                            clearSecrets()
                            editing = true
                        },
                        enabled = !busy && state.pending == null,
                        modifier = Modifier.fillMaxWidth().testTag("sesame-edit"),
                    ) { Text("設定を変更") }
                    TextButton(
                        onClick = { removal = registration },
                        enabled = !busy && state.pending == null,
                        modifier = Modifier.fillMaxWidth().testTag("sesame-remove"),
                    ) { Text("登録を解除", color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            if (editing && loaded) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        work("設定を保存しています…") {
                            if (controller.save(name, deviceId, apiKey, secretKey)) {
                                clearSecrets()
                                editing = false
                            }
                        }
                    },
                    modifier = Modifier.testTag("sesame-save"),
                ) { Text("保存") }
            } else {
                TextButton(enabled = !busy, onClick = ::close, modifier = Modifier.testTag("sesame-close")) {
                    Text("閉じる")
                }
            }
        },
        dismissButton = if (editing) {
            {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        clearSecrets()
                        focus.clearFocus()
                        if (registration == null) close() else editing = false
                    },
                    modifier = Modifier.testTag("sesame-edit-cancel"),
                ) { Text(if (registration == null) "閉じる" else "戻る") }
            }
        } else null,
    )

    state.pending?.let { pending ->
        val expired = elapsedMs >= pending.expiresAtMonotonicMs
        SesameActionConfirmation(
            pending = pending,
            busy = busy,
            expired = expired,
            progress = if (busy) sesameProgressLabel(state.phase, localProgress) else null,
            onConfirm = {
                work("操作を確認しています…") {
                    controller.confirm(pending.id, authenticateUnlock)
                }
            },
            onCancel = { if (!busy) controller.cancelPending(pending.id) },
        )
    }
    if (removal != null || resetUnreadable) {
        val target = removal
        val stillCurrent = if (target != null) registration?.revision == target.revision else registration == null
        AlertDialog(
            onDismissRequest = {
                if (!busy) {
                    removal = null
                    resetUnreadable = false
                }
            },
            properties = DialogProperties(
                securePolicy = SecureFlagPolicy.SecureOn,
                dismissOnBackPress = !busy,
                dismissOnClickOutside = !busy,
            ),
            title = { Text("SESAMEの登録を解除") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (target != null) "このLAMIに保存した「${target.name}」の接続設定と鍵情報を削除します。"
                        else "このLAMIに保存したSESAMEの接続設定と鍵情報を削除します。読み込めないため、登録先の名前は確認できません。")
                    Text("再び利用するには登録が必要です。")
                    if (!stillCurrent) Text("登録内容が変わりました。画面を閉じて確認し直してください。")
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && stillCurrent,
                    onClick = {
                        work("登録を解除しています…") {
                            val current = controller.state.value.registration
                            val matches = if (target != null) current?.revision == target.revision else current == null
                            if (matches && controller.clear()) {
                                clearSecrets()
                                name = "玄関"
                                deviceId = ""
                                editing = true
                            }
                            removal = null
                            resetUnreadable = false
                        }
                    },
                    modifier = Modifier.testTag("sesame-remove-confirm"),
                ) { Text("登録を解除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { removal = null; resetUnreadable = false }) { Text("取り消す") }
            },
        )
    }
}

@Composable
private fun SesameStatusCard(
    registration: SesameRegistration,
    snapshot: SesameSnapshot?,
    nowMs: Long,
    uncertain: Boolean,
) {
    val fresh = snapshot != null && snapshot.isCurrent(nowMs) && snapshot.wifiConnected != false && !uncertain
    Card(Modifier.fillMaxWidth().testTag("sesame-status-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(registration.name, style = MaterialTheme.typography.titleMedium)
            Text(
                when {
                    snapshot == null -> "状態は未確認です"
                    fresh -> "取得した鍵の状態"
                    else -> "前回の状態"
                },
                modifier = Modifier.testTag("sesame-state-freshness"),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                when (snapshot?.lockState) {
                    SesameLockState.LOCKED -> "施錠"
                    SesameLockState.UNLOCKED -> "解錠"
                    SesameLockState.MOVED -> "中間の位置"
                    SesameLockState.UNKNOWN, null -> "不明"
                },
                modifier = Modifier.testTag("sesame-lock-state"),
                style = MaterialTheme.typography.headlineSmall,
            )
            if (snapshot == null) {
                Text("「状態を更新」でセサミの状態を確認できます。")
            } else {
                if (!fresh) Text("現在の状態は未確認です。更新して確認してください。")
                Text(
                    "電池：${snapshot.batteryPercent?.let { "$it％" } ?: "不明"}" +
                        (snapshot.batteryVoltage?.let { "（${String.format(Locale.JAPAN, "%.2f", it)} V）" } ?: ""),
                    modifier = Modifier.testTag("sesame-battery"),
                )
                Text(
                    "Wi-Fi経由の接続：${when (snapshot.wifiConnected) {
                        true -> "取得時は接続あり"
                        false -> "取得時は切断"
                        null -> "未確認"
                    }}",
                    modifier = Modifier.testTag("sesame-wifi"),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "本体の更新：${sesameTimeLabel(snapshot.observedAtMs)}",
                    modifier = Modifier.testTag("sesame-observed-at"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "LAMIの取得：${sesameTimeLabel(snapshot.receivedAtMs)}",
                    modifier = Modifier.testTag("sesame-received-at"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "ドアの開閉は確認できません。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SesameActionConfirmation(
    pending: SesamePendingAction,
    busy: Boolean,
    expired: Boolean,
    progress: String?,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val unlocking = pending.action == SesameAction.UNLOCK
    AlertDialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(
            securePolicy = SecureFlagPolicy.SecureOn,
            dismissOnBackPress = !busy,
            dismissOnClickOutside = !busy,
        ),
        title = { Text(if (unlocking) "解錠の確認" else "施錠の確認") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("「${pending.registration.name}」を${if (unlocking) "解錠" else "施錠"}します。")
                if (unlocking) Text("続けると、端末で本人確認を行います。")
                if (expired && !busy) {
                    Text("確認の有効期限が切れました。取り消して操作を選び直してください。")
                }
                progress?.let {
                    Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && !expired,
                onClick = onConfirm,
                modifier = Modifier.testTag("sesame-action-confirm"),
            ) { Text(if (unlocking) "本人確認して解錠" else "施錠する") }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onCancel, modifier = Modifier.testTag("sesame-action-cancel")) {
                Text("取り消す")
            }
        },
    )
}

@Composable
private fun SesamePanelMessage(message: String, isError: Boolean = false) {
    Text(
        message,
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }
            .testTag("sesame-message"),
        style = MaterialTheme.typography.bodyMedium,
        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun sesameProgressLabel(phase: SesameOperationPhase, fallback: String): String = when (phase) {
    SesameOperationPhase.READING -> "読み込んでいます…"
    SesameOperationPhase.AUTHENTICATING -> "本人確認を待っています…"
    SesameOperationPhase.SENDING -> "指示を送信しています…"
    SesameOperationPhase.VERIFYING -> "操作後の状態を確認しています…"
    else -> fallback.ifBlank { "読み込んでいます…" }
}

private fun sesameTimeLabel(timeMs: Long?): String = timeMs?.let {
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM, Locale.JAPAN).format(Date(it))
} ?: "時刻不明"
