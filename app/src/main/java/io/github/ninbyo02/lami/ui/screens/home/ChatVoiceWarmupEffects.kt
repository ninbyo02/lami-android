package io.github.ninbyo02.lami.ui.screens.home

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import io.github.ninbyo02.lami.assistant.WakeWordStandbyStatus
import io.github.ninbyo02.lami.laya.LayaChatTrial
import io.github.ninbyo02.lami.tts.ChatVoiceWarmupCoordinator
import io.github.ninbyo02.lami.tts.ChatVoiceWarmupState
import io.github.ninbyo02.lami.tts.LamiSelectedVoiceEngine
import io.github.ninbyo02.lami.tts.WakeReplyPreparer
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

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
    wakeReplies: WakeReplyPreparer,
    wakeReplyPreparationAllowed: Boolean,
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
    val wakeEnabled by remember(app) {
        SettingsPreferences(app).wakeWordConfigurationFlow.map { it.enabled }.distinctUntilChanged()
    }.collectAsState(initial = false)
    val interactiveMicrophones by WakeWordStandby.interactiveMicrophoneUsers.collectAsState()
    val playbackUsers by WakeWordStandby.playbackUsers.collectAsState()
    val wakeStatus by WakeWordStandby.status.collectAsState()
    var memoryLimited by remember(coordinator) { mutableStateOf(false) }
    val wakeRepliesActive = wakeEnabled && ordinaryChat && state.resumed && !inferenceRunning && !speaking && !memoryLimited
    val prepareWakeReplies = wakeRepliesActive && wakeReplyPreparationAllowed && interactiveMicrophones == 0 && playbackUsers == 0 &&
        wakeStatus != WakeWordStandbyStatus.VERIFYING
    DisposableEffect(app, wakeRepliesActive) {
        val runtime = if (wakeRepliesActive) LayaChatTrial.retainWakeReplyRuntime(app) else null
        onDispose { runtime?.close() }
    }
    LaunchedEffect(app, wakeReplies, selectedVoice, prepareWakeReplies) {
        if (!prepareWakeReplies) return@LaunchedEffect
        // Yield startup and an incoming assistant invocation before preparing optional speech.
        delay(250)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            launch { LayaChatTrial.prewarmWakeReplyRouter(app) }
            if (selectedVoice != null) wakeReplies.prewarm(selectedVoice)
        }
    }
    LaunchedEffect(coordinator, state) {
        // A queued composition effect must not undo a newer ON_STOP release.
        coordinator.update(state.copy(resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)))
    }
    DisposableEffect(coordinator, app, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) coordinator.onStopped()
            if (event == Lifecycle.Event.ON_RESUME) {
                memoryLimited = false
                coordinator.update(latestState.copy(resumed = true))
            }
        }
        val memory = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            override fun onLowMemory() {
                memoryLimited = true
                coordinator.onMemoryPressure()
            }
            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) onLowMemory()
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
