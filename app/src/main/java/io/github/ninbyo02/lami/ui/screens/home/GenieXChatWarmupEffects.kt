package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Prepare selected text weights while chat is foreground; submitted requests never await this effect. */
@Composable
internal fun GenieXChatWarmupEffects(client: GenieXClient, route: GenieXRoute?, enabled: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Keep weights while temporary speech/permission dialogs cover the visible chat.
    DisposableEffect(client, route, enabled, lifecycle) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val residency = if (enabled && route?.compute == ComputeTarget.NPU) {
            GenieXTextResidency(scope) { client.bindResidentText(route) }
        } else null
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> residency?.started()
                Lifecycle.Event.ON_STOP -> residency?.stopped()
                Lifecycle.Event.ON_DESTROY -> residency?.close()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) residency?.started()
        onDispose {
            lifecycle.removeObserver(observer)
            residency?.close()
            scope.cancel()
        }
    }
}
