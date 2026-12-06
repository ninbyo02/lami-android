package io.github.ninbyo02.lami.ui.screens.home

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.tts.ChatVoiceWarmupCoordinator
import io.github.ninbyo02.lami.tts.ChatVoiceWarmupState
import io.github.ninbyo02.lami.tts.LamiSelectedVoiceEngine

/** Uses the selected engine's existing asynchronous session; never waits in the composer. */
@Composable
internal fun ChatVoiceWarmupEffects(
    context: Context,
    controller: LamiSelectedVoiceEngine,
    enabled: Boolean,
    selectedVoice: String?,
    inferenceRunning: Boolean,
    ordinaryChat: Boolean,
    speaking: Boolean,
) {
    val app = context.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val coordinator = remember(controller, app, lifecycle) {
        ChatVoiceWarmupCoordinator(controller::prepareForReply, controller::releaseIdlePreparedModel,
            controller::releasePreparedModel)
    }
    val state = ChatVoiceWarmupState(enabled, selectedVoice, ordinaryChat,
        lifecycleState.isAtLeast(Lifecycle.State.RESUMED), inferenceRunning, speaking)
    val latestState by rememberUpdatedState(state)
    LaunchedEffect(coordinator, state) {
        // A queued composition effect must not undo a newer ON_STOP release.
        coordinator.update(state.copy(resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)))
    }
    DisposableEffect(coordinator, app, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) coordinator.onStopped()
            if (event == Lifecycle.Event.ON_RESUME) coordinator.update(latestState.copy(resumed = true))
        }
        val memory = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            override fun onLowMemory() = coordinator.onMemoryPressure()
            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) coordinator.onMemoryPressure()
            }
        }
        lifecycle.addObserver(observer)
        app.registerComponentCallbacks(memory)
        onDispose {
            coordinator.dispose()
            lifecycle.removeObserver(observer)
            app.unregisterComponentCallbacks(memory)
        }
    }
}
