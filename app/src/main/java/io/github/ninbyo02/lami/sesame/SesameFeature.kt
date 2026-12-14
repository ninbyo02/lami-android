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
import java.util.concurrent.atomic.AtomicBoolean

internal object SesameFeature {
    @Volatile private var shared: SesameController? = null

    fun controller(context: Context): SesameController = shared ?: synchronized(this) {
        shared ?: SesameController(
            store = AndroidSesameConfigStore(context.applicationContext),
            api = SesameApiClient(),
            monotonicMs = SystemClock::elapsedRealtime,
        ).also { shared = it }
    }
}

/** Same native panel in Settings and chat; opening it never executes a command. */
@Composable
internal fun SesameFeatureDialog(
    request: SesameChatRequest = SesameChatRequest.OPEN,
    requestedTargetName: String? = null,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val controller = remember(context.applicationContext) { SesameFeature.controller(context) }
    val authenticating = remember { AtomicBoolean(false) }
    val latestClose by rememberUpdatedState(onClose)

    DisposableEffect(owner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            // The OS PIN screen may stop our Activity while authentication is in progress.
            // Its coroutine separately requires the Activity to resume before returning success.
            if (event == Lifecycle.Event.ON_STOP && !authenticating.get()) {
                val current = controller.state.value
                current.pending?.let { controller.cancelPending(it.id) }
                if (current.pending != null || current.busy) latestClose()
                // Keep an idle setup form in memory so the user can copy UUID/key values
                // from the official app. No request is resumed or sent on returning.
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            controller.state.value.pending?.let { controller.cancelPending(it.id) }
        }
    }
    SesamePanel(
        controller = controller,
        authenticateUnlock = { pending ->
            authenticating.set(true)
            try { authenticateSesameUnlock(context, pending) }
            finally { authenticating.set(false) }
        },
        initialAction = when (request) {
            SesameChatRequest.LOCK -> SesameAction.LOCK
            SesameChatRequest.UNLOCK -> SesameAction.UNLOCK
            else -> null
        },
        refreshOnOpen = request == SesameChatRequest.STATUS,
        requestedTargetName = requestedTargetName,
        onClose = onClose,
    )
}
