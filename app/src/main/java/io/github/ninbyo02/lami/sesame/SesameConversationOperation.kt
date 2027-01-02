package io.github.ninbyo02.lami.sesame

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One conversation request. It returns an immutable result only after controller cleanup.
 * The owner removes this composable after onFinished; a terminal result is never also a close.
 */
@Composable
internal fun SesameConversationOperation(
    controller: SesameController,
    request: SesameChatRequest,
    requestedTargetName: String?,
    forceConfirmation: Boolean,
    confirmedInConversation: Boolean,
    expectedRegistration: SesameRegistration?,
    expectedDeviceProposal: io.github.ninbyo02.lami.laya.LayaDeviceProposal?,
    authenticateUnlock: suspend (SesamePendingAction) -> Boolean,
    onPendingPrepared: (SesamePendingAction) -> Unit,
    onFinished: (SesameOperationResult) -> Unit,
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val preferences = remember(context.applicationContext) {
        SesameConversationPreferences(context)
    }
    val latestFinished by rememberUpdatedState(onFinished)
    val delivered = remember { AtomicBoolean(false) }
    val requestId = remember { UUID.randomUUID().toString() }
    var running by remember { mutableStateOf(true) }
    var waitingForConfirmation by remember { mutableStateOf(false) }
    var pendingToConfirm by remember { mutableStateOf<SesamePendingAction?>(null) }
    var requestRegistration by remember { mutableStateOf(expectedRegistration) }
    var elapsedMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val action = when (request) {
        SesameChatRequest.LOCK -> SesameAction.LOCK
        SesameChatRequest.UNLOCK -> SesameAction.UNLOCK
        else -> null
    }

    fun localResult(
        outcome: SesameOperationOutcome,
        message: String,
        pending: SesamePendingAction? = pendingToConfirm,
    ): SesameOperationResult = SesameOperationResult(
        operationId = pending?.id ?: requestId,
        registration = pending?.registration ?: requestRegistration,
        action = action,
        outcome = outcome,
        snapshot = controller.state.value.snapshot,
        completedAtMs = System.currentTimeMillis(),
        commandAttempted = false,
        safeMessage = message,
    )

    fun finish(result: SesameOperationResult) {
        // This is called after an awaited controller operation returns, never from a phase
        // transition. An unrelated operation must not prevent this request from completing.
        running = false
        waitingForConfirmation = false
        pendingToConfirm = null
        if (delivered.compareAndSet(false, true)) latestFinished(result)
    }

    fun cancelConfirmation(message: String = "操作を取り消しました。鍵の操作は送信していません。") {
        if (running || delivered.get()) return
        val pending = pendingToConfirm
        pending?.let { controller.cancelPending(it.id) }
        finish(localResult(SesameOperationOutcome.CANCELLED, message, pending))
    }

    fun matchesDevice(registration: SesameRegistration): Boolean {
        val expected = expectedDeviceProposal ?: return false
        return io.github.ninbyo02.lami.laya.LayaDeviceGate.matches(expected,
            sesameDeviceProposal(expected.raw, request, requestedTargetName, registration)) { !delivered.get() }
    }

    suspend fun execute(pending: SesamePendingAction) {
        if (!matchesDevice(pending.registration) || pending.action != action) {
            controller.cancelPending(pending.id)
            finish(localResult(SesameOperationOutcome.CANCELLED, "鍵の対象または操作が変わりました。送信していません。", pending))
            return
        }
        running = true
        waitingForConfirmation = false
        val result = controller.confirm(pending.id, authenticateUnlock)
        // confirm() has already executed its finally block before returning this result.
        running = false
        if (result != null) finish(result)
        else {
            val current = controller.state.value
            val attached = current.pending?.id == pending.id
            val mightHaveSent = attached && current.phase in setOf(
                SesameOperationPhase.SENDING, SesameOperationPhase.VERIFYING, SesameOperationPhase.UNKNOWN,
            )
            if (attached) controller.cancelPending(pending.id)
            finish(localResult(
                if (mightHaveSent) SesameOperationOutcome.UNKNOWN else SesameOperationOutcome.CANCELLED,
                if (mightHaveSent) "鍵への要求が届いた可能性があります。状態を再確認してください。"
                    else "今回の操作は終了しました。必要な場合はあらためて依頼してください。",
                pending,
            ).copy(commandAttempted = mightHaveSent))
        }
    }

    LaunchedEffect(controller, request, requestedTargetName, forceConfirmation, confirmedInConversation, expectedRegistration, expectedDeviceProposal) {
        val existing = controller.state.value
        if (existing.busy || existing.pending != null) {
            running = false
            finish(localResult(
                SesameOperationOutcome.FAILED,
                "セサミの別の処理が進行中です。完了後にあらためて依頼してください。",
            ))
            return@LaunchedEffect
        }
        // Registration lookup must not call controller.reload(), which revokes pending work.
        val registration = SesameFeature.readRegistration(context)
        requestRegistration = registration
        if (registration == null) {
            running = false
            finish(localResult(
                SesameOperationOutcome.FAILED,
                "セサミの登録情報を確認できません。Settingsの「セサミの鍵」で設定してください。",
            ))
            return@LaunchedEffect
        }
        if (expectedRegistration != null && (
                registration.deviceId != expectedRegistration.deviceId ||
                registration.revision != expectedRegistration.revision ||
                registration.name != expectedRegistration.name
            )) {
            running = false
            finish(localResult(
                SesameOperationOutcome.CANCELLED,
                "依頼の後に鍵の登録が変わったため、操作を取り消しました。対象を確認してあらためて依頼してください。",
            ))
            return@LaunchedEffect
        }
        if (requestedTargetName != null && registration.name != requestedTargetName) {
            running = false
            finish(localResult(
                SesameOperationOutcome.FAILED,
                "「" + requestedTargetName + "」として登録された鍵がありません。登録名を確認してください。",
            ))
            return@LaunchedEffect
        }
        if (!matchesDevice(registration)) {
            finish(localResult(SesameOperationOutcome.CANCELLED, "鍵の対象または操作を照合できません。送信していません。"))
            return@LaunchedEffect
        }
        val afterLookup = controller.state.value
        if (afterLookup.busy || afterLookup.pending != null) {
            running = false
            finish(localResult(
                SesameOperationOutcome.FAILED,
                "セサミの別の処理が進行中です。完了後にあらためて依頼してください。",
            ))
            return@LaunchedEffect
        }
        if (request == SesameChatRequest.STATUS) {
            val result = controller.refresh(expectedRegistration = registration)
            running = false
            if (result != null) finish(result)
            else finish(localResult(
                SesameOperationOutcome.FAILED,
                "セサミの別の処理が進行中です。完了後に状態を確認してください。",
            ))
            return@LaunchedEffect
        }
        if (action == null) {
            running = false
            finish(localResult(SesameOperationOutcome.CANCELLED, "鍵の操作は指定されていません。"))
            return@LaunchedEffect
        }
        val pending = controller.prepare(action, expectedRegistration = registration)
        if (pending == null) {
            running = false
            finish(localResult(
                SesameOperationOutcome.FAILED,
                controller.state.value.message ?: "鍵の操作を準備できませんでした。",
            ))
            return@LaunchedEffect
        }
        if (pending.registration != registration) {
            controller.cancelPending(pending.id)
            running = false
            finish(localResult(
                SesameOperationOutcome.CANCELLED,
                "操作の準備中に鍵の登録が変わりました。対象を確認してあらためて依頼してください。",
                pending,
            ))
            return@LaunchedEffect
        }
        pendingToConfirm = pending
        onPendingPrepared(pending)
        if (action == SesameAction.UNLOCK ||
            (!forceConfirmation && (confirmedInConversation || preferences.skipsLockConfirmation(pending.registration)))) {
            execute(pending)
        } else {
            running = false
            waitingForConfirmation = true
        }
    }

    LaunchedEffect(waitingForConfirmation, pendingToConfirm?.id) {
        val pending = pendingToConfirm ?: return@LaunchedEffect
        while (waitingForConfirmation && !delivered.get()) {
            elapsedMs = SystemClock.elapsedRealtime()
            if (elapsedMs >= pending.expiresAtMonotonicMs) {
                cancelConfirmation("確認の時間が切れたため、操作を取り消しました。")
                break
            }
            delay(500)
        }
    }

    val registrationName = pendingToConfirm?.registration?.name ?: requestRegistration?.name ?: requestedTargetName ?: "セサミ"
    val label = when {
        waitingForConfirmation -> registrationName + "を施錠"
        state.phase == SesameOperationPhase.AUTHENTICATING -> registrationName + "を解錠"
        action == SesameAction.LOCK -> registrationName + "の施錠"
        action == SesameAction.UNLOCK -> registrationName + "の解錠"
        else -> registrationName + "の状態確認"
    }
    AlertDialog(
        onDismissRequest = { cancelConfirmation() },
        properties = DialogProperties(
            securePolicy = SecureFlagPolicy.SecureOn,
            dismissOnBackPress = !running,
            dismissOnClickOutside = !running,
        ),
        modifier = Modifier.testTag("sesame-conversation-operation"),
        title = { Text(label) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (waitingForConfirmation) {
                    Text("「" + registrationName + "」の鍵を施錠します。")
                } else {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(24.dp))
                        Text(
                            when (state.phase) {
                                SesameOperationPhase.AUTHENTICATING -> "端末の本人確認をお願いします。"
                                SesameOperationPhase.SENDING -> "鍵に操作を要求しています。"
                                SesameOperationPhase.VERIFYING -> "操作後の鍵の状態を確認しています。"
                                else -> "接続と鍵の状態を確認しています。"
                            },
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                Text(
                    "結果は会話に表示され、この画面は自動で閉じます。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            if (waitingForConfirmation) {
                TextButton(
                    enabled = !running && pendingToConfirm != null,
                    onClick = {
                        val pending = pendingToConfirm ?: return@TextButton
                        if (!running && !delivered.get()) {
                            // Claim the click synchronously so two taps cannot launch two operations.
                            running = true
                            waitingForConfirmation = false
                            scope.launch { execute(pending) }
                        }
                    },
                    modifier = Modifier.testTag("sesame-conversation-confirm"),
                ) { Text("施錠する") }
            }
        },
        dismissButton = {
            if (waitingForConfirmation) {
                TextButton(
                    onClick = { cancelConfirmation() },
                    modifier = Modifier.testTag("sesame-conversation-cancel"),
                ) { Text("取り消す") }
            }
        },
    )
}
