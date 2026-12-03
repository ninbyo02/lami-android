package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.isDailyRemoteChatAction
import io.github.ninbyo02.lami.infrared.newRemoteControlRequestId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Ephemeral dedicated mode: no chat history, recognition, or ordinary assistant output enters it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemoteControlChatSheet(
    model: RemoteControlChatModel,
    apiFactory: (() -> Boolean) -> RemoteControlApi,
    onDismiss: () -> Unit,
    permissions: RemoteChatPermissions? = null,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val open = remember { AtomicBoolean(true) }
    val foreground = remember { AtomicBoolean(true) }
    var foregroundUi by remember { mutableStateOf(true) }
    val activeRequest = remember { AtomicReference<AtomicBoolean?>(null) }
    val writeStarted = remember { AtomicBoolean(false) }
    val modelBusy by RemoteControlChatModelLease.busy.collectAsState()
    var prompt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<RemoteControlChatOutcome?>(null) }
    var progress by remember { mutableStateOf("家電名と操作を入力してください。") }
    var job by remember { mutableStateOf<Job?>(null) }
    var pendingConfirmation by remember { mutableStateOf<SheetConfirmation?>(null) }
    fun cancel() {
        activeRequest.getAndSet(null)?.set(false)
        pendingConfirmation?.accepted?.complete(false)
        pendingConfirmation = null
        if (busy) outcome = if (writeStarted.get()) RemoteControlChatOutcome(
            "中止を要求しました。既に始まった送信は完了する場合があります。家電の反応を確認してください。",
            "", 0, writeAttempted = true, statusLabel = "送信結果未確認")
        else RemoteControlChatOutcome("処理を中止しました。送信は行っていません。", "", 0, statusLabel = "中止・送信なし")
        job?.cancel()
    }
    fun close() { open.set(false); cancel(); onDismiss() }
    DisposableEffect(context) {
        val lifecycle = context.lifecycleOwner()?.lifecycle
        foregroundUi = lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
        foreground.set(foregroundUi)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> {
                    foreground.set(false); foregroundUi = false; cancel(); progress = "処理を中止しました。"
                }
                Lifecycle.Event.ON_RESUME -> { foreground.set(true); foregroundUi = true }
                else -> Unit
            }
        }
        lifecycle?.addObserver(observer)
        onDispose { open.set(false); cancel(); lifecycle?.removeObserver(observer) }
    }
    ModalBottomSheet(onDismissRequest = ::close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = Modifier.testTag("remote-control-chat-sheet")) {
        Column(Modifier.fillMaxWidth().imePadding().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("家電操作", style = MaterialTheme.typography.titleLarge)
            Text("ここで実行した指示だけを家電へ送ります。家電名と操作を1つずつ指定してください。", style = MaterialTheme.typography.bodyMedium)
            Text("チャットと同じモデルが、家電名と操作を確認して実行します。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(value = prompt, onValueChange = { if (it.length <= 500) prompt = it }, enabled = !busy,
                label = { Text("家電への指示") }, minLines = 2, modifier = Modifier.fillMaxWidth().testTag("remote-control-chat-input"))
            Text(outcome?.statusLabel ?: if (busy) "確認中" else "送信なし", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.testTag("remote-control-chat-execution"))
            Text(outcome?.message ?: progress, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("remote-control-chat-status"))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (busy) Button(onClick = { cancel() }, modifier = Modifier.testTag("remote-control-chat-cancel")) { Text("中止") }
                else Button(enabled = prompt.isNotBlank() && foregroundUi && !modelBusy, modifier = Modifier.testTag("remote-control-chat-run"), onClick = {
                    focusManager.clearFocus()
                    keyboard?.hide()
                    val valid = AtomicBoolean(true)
                    activeRequest.getAndSet(valid)?.set(false)
                    val isActive = { open.get() && foreground.get() && valid.get() && activeRequest.get() === valid }
                    val writeAllowed = AtomicReference<() -> Boolean>({ true })
                    val api = apiFactory { isActive() && writeAllowed.get().invoke() }
                    writeStarted.set(false)
                    val requestModel = model
                    val command = prompt.trim()
                    val requestId = newRemoteControlRequestId()
                    val agent = RemoteControlChatAgent(
                        ApiRemoteControlChatTools(api), requestModel, isActive,
                        onWriteStarted = { writeStarted.set(true) },
                        authorizeWrite = { device, action, label ->
                            val daily = action?.let { isDailyRemoteChatAction(device, it) } ?: device.supportsAcState
                            val authorization = permissions?.authorize(device, daily) {
                                if (!isActive()) return@authorize false
                                val pending = SheetConfirmation(RemoteChatConfirmation(requestId, device.name, label))
                                pendingConfirmation = pending
                                try {
                                    withTimeoutOrNull(60_000L) { pending.accepted.await() } == true
                                } finally {
                                    if (pendingConfirmation === pending) pendingConfirmation = null
                                }
                            } ?: RemoteChatAuthorization.Allowed()
                            when (authorization) {
                                is RemoteChatAuthorization.Allowed -> {
                                    writeAllowed.set(authorization.isCurrent)
                                    null
                                }
                                is RemoteChatAuthorization.Denied -> authorization.reason
                            }
                        },
                    )
                    outcome = null; busy = true; progress = "機器と操作を確認しています…"
                    job = scope.launch {
                        try {
                            val result = RemoteControlChatModelLease.run {
                                try { agent.run(command, requestId) }
                                finally { withContext(NonCancellable + Dispatchers.IO) { requestModel.finishSession() } }
                            }
                            if (isActive()) outcome = result
                        }
                        catch (_: CancellationException) {
                            if (open.get() && outcome == null) outcome = RemoteControlChatOutcome(
                                if (writeStarted.get()) "送信結果を確認できません。自動では再送しません。" else "処理を中止しました。送信は行っていません。",
                                requestId, 0, writeAttempted = writeStarted.get(), statusLabel = if (writeStarted.get()) "送信結果未確認" else "中止・送信なし")
                        }
                        catch (_: Exception) {
                            if (isActive()) outcome = RemoteControlChatOutcome("操作を完了できませんでした。登録内容と接続を確認してください。",
                                requestId, 0, writeAttempted = writeStarted.get(), statusLabel = if (writeStarted.get()) "送信結果未確認" else "送信なし")
                        }
                        finally { valid.set(false); if (activeRequest.compareAndSet(valid, null) || activeRequest.get() == null) busy = false }
                    }
                }) { Text("実行") }
                TextButton(onClick = ::close, modifier = Modifier.testTag("remote-control-chat-close")) { Text("閉じる") }
            }
        }
    }
    pendingConfirmation?.let { pending ->
        RemoteChatConfirmationDialog(
            pending.description,
            onConfirm = { pending.accepted.complete(true) },
            onCancel = { pending.accepted.complete(false) },
        )
    }
}

private class SheetConfirmation(val description: RemoteChatConfirmation) {
    val accepted = CompletableDeferred<Boolean>()
}

private fun Context.lifecycleOwner(): LifecycleOwner? {
    var current: Context = this
    repeat(12) {
        if (current is LifecycleOwner) return current as LifecycleOwner
        current = (current as? ContextWrapper)?.baseContext ?: return null
    }
    return null
}
