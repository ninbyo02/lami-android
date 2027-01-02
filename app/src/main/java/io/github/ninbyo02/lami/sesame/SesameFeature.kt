package io.github.ninbyo02.lami.sesame

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object SesameFeature {
    @Volatile private var shared: SesameController? = null

    fun controller(context: Context): SesameController = shared ?: synchronized(this) {
        shared ?: SesameController(
            store = AndroidSesameConfigStore(context.applicationContext),
            api = SesameApiClient(),
            monotonicMs = SystemClock::elapsedRealtime,
        ).also { shared = it }
    }

    /** Read public routing information without revoking any pending controller operation. */
    suspend fun readRegistration(context: Context): SesameRegistration? = withContext(Dispatchers.IO) {
        runCatching { AndroidSesameConfigStore(context.applicationContext).load()?.registration() }.getOrNull()
    }
}

/**
 * Settings retains the full panel. A conversation operation returns a terminal result and
 * its owner removes the UI. onOperationFinished and onClose are mutually exclusive for a turn.
 */
@Composable
internal fun SesameFeatureDialog(
    request: SesameChatRequest = SesameChatRequest.OPEN,
    requestedTargetName: String? = null,
    conversationMode: Boolean = false,
    forceConfirmation: Boolean = false,
    confirmedInConversation: Boolean = false,
    expectedRegistration: SesameRegistration? = null,
    expectedDeviceProposal: io.github.ninbyo02.lami.laya.LayaDeviceProposal? = null,
    conversationRequestId: String? = null,
    onPendingPrepared: (SesamePendingAction) -> Unit = {},
    onOperationFinished: (SesameOperationResult) -> Unit = {},
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val controller = remember(context.applicationContext) { SesameFeature.controller(context) }
    val authenticating = remember { AtomicBoolean(false) }
    val terminalDelivered = remember { AtomicBoolean(false) }
    val fallbackOperationId = remember(conversationRequestId) { conversationRequestId ?: UUID.randomUUID().toString() }
    val ownedPending = remember { AtomicReference<SesamePendingAction?>(null) }
    val latestPrepared by rememberUpdatedState(onPendingPrepared)
    val latestClose by rememberUpdatedState(onClose)
    val latestFinished by rememberUpdatedState(onOperationFinished)
    val transientOperation = conversationMode && request != SesameChatRequest.OPEN

    fun deliver(result: SesameOperationResult) {
        if (terminalDelivered.compareAndSet(false, true)) latestFinished(result)
    }

    fun interruptOwnedRequest(): SesameOperationResult = ownedPending.get()?.let(controller::interruptOwned)
        ?: unpreparedSesameCancellation(
            fallbackOperationId,
            expectedRegistration,
            when (request) {
                SesameChatRequest.LOCK -> SesameAction.LOCK
                SesameChatRequest.UNLOCK -> SesameAction.UNLOCK
                else -> null
            },
            System.currentTimeMillis(),
        )

    DisposableEffect(owner, controller, transientOperation, request) {
        val observer = LifecycleEventObserver { _, event ->
            // The OS PIN screen may stop our Activity while authentication is in progress.
            // Authentication separately requires a resumed Activity before it permits sending.
            if (event == Lifecycle.Event.ON_STOP && !authenticating.get()) {
                val current = controller.state.value
                if (transientOperation) {
                    deliver(interruptOwnedRequest())
                } else {
                    current.pending?.let { controller.cancelPending(it.id) }
                    if (current.pending != null || current.busy) latestClose()
                }
                // An idle setup form remains in memory when copying values from the official app.
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            if (transientOperation) {
                // The per-action receipt survives controller cleanup and belongs to this request.
                // Auto-close after normal completion is already sealed by terminalDelivered.
                deliver(interruptOwnedRequest())
            } else {
                controller.state.value.pending?.let { controller.cancelPending(it.id) }
            }
        }
    }

    val authenticate: suspend (SesamePendingAction) -> Boolean = { pending ->
        authenticating.set(true)
        try { authenticateSesameUnlock(context, pending) }
        finally { authenticating.set(false) }
    }

    if (transientOperation) {
        SesameConversationOperation(
            controller = controller,
            request = request,
            requestedTargetName = requestedTargetName,
            forceConfirmation = forceConfirmation,
            confirmedInConversation = confirmedInConversation,
            expectedRegistration = expectedRegistration,
            expectedDeviceProposal = expectedDeviceProposal,
            authenticateUnlock = authenticate,
            onPendingPrepared = {
                ownedPending.set(it)
                latestPrepared(it)
            },
            onFinished = ::deliver,
        )
    } else {
        SesamePanel(
            controller = controller,
            authenticateUnlock = authenticate,
            initialAction = when (request) {
                SesameChatRequest.LOCK -> SesameAction.LOCK
                SesameChatRequest.UNLOCK -> SesameAction.UNLOCK
                else -> null
            },
            refreshOnOpen = request == SesameChatRequest.STATUS,
            requestedTargetName = requestedTargetName,
            onClose = { if (terminalDelivered.compareAndSet(false, true)) latestClose() },
        )
    }
}
