package io.github.ninbyo02.lami.assistant

import io.github.ninbyo02.lami.branding.LamiNotificationIcons
import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.service.voice.VoiceInteractionService
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.asr.WakeWordListener
import io.github.ninbyo02.lami.asr.foundation.audio.AudioCaptureException
import io.github.ninbyo02.lami.asr.foundation.audio.AudioCaptureFailure
import io.github.ninbyo02.lami.asr.foundation.wake.JapaneseWakeWord
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordConfiguration
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordDetection
import io.github.ninbyo02.lami.asr.platform.sva.SvaLocalShell
import io.github.ninbyo02.lami.asr.platform.sva.SvaShellConnection
import io.github.ninbyo02.lami.asr.platform.sva.SvaStandbyRecovery
import io.github.ninbyo02.lami.asr.platform.sva.SvaWakeWordStore
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveConversationAudioRoute
import io.github.ninbyo02.lami.ui.screens.home.selectLiveConversationOutput
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.FileDescriptor
import java.io.PrintWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class WakeWordMicrophoneSelection(
    val headsetDeviceId: Int? = null,
    val awaitingHeadset: Boolean = false,
)

internal fun selectWakeWordMicrophone(
    preference: LiveConversationMicPreference,
    availableHeadsetId: Int?,
    bluetoothButtonStandby: Boolean = false,
): WakeWordMicrophoneSelection {
    // A classic headset's multi-function button controls the HFP audio link
    // while SCO is active. Keep that link free for media-button delivery.
    if (bluetoothButtonStandby) return WakeWordMicrophoneSelection()
    return when (preference) {
        LiveConversationMicPreference.AUTO -> WakeWordMicrophoneSelection(availableHeadsetId)
        LiveConversationMicPreference.PHONE -> WakeWordMicrophoneSelection()
        LiveConversationMicPreference.HEADSET -> WakeWordMicrophoneSelection(availableHeadsetId, availableHeadsetId == null)
    }
}

/** Android binds the selected assistant on its own, including when the chat is not open. */
class LamiVoiceInteractionService : VoiceInteractionService() {
    private data class StandbyConfiguration(
        val wake: WakeWordConfiguration,
        val paused: Boolean,
        val revision: Long,
        val microphone: WakeWordMicrophoneSelection,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preferences by lazy { SettingsPreferences(applicationContext) }
    private val handoffInProgress = MutableStateFlow(false)
    private val audioModeNormal = MutableStateFlow(true)
    private val availableHeadsetId = MutableStateFlow<Int?>(null)
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        audioModeNormal.value = mode == AudioManager.MODE_NORMAL
    }
    private val headsetDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refreshHeadsetSelection()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refreshHeadsetSelection()
    }
    private var preferencesJob: Job? = null
    private var handoffJob: Job? = null
    private var inForeground = false
    private var ready = false
    private var modeListenerRegistered = false
    private var headsetDeviceCallbackRegistered = false

    override fun onReady() {
        super.onReady()
        if (!scope.isActive || !isSelected(this) || (ready && preferencesJob?.isActive == true)) return
        if (!ready) {
            refreshAudioState()
            try {
                audio.addOnModeChangedListener(mainExecutor, modeListener)
                modeListenerRegistered = true
            } catch (failure: RuntimeException) {
                Log.w(TAG, "audio_mode_listener_unavailable", failure)
            }
            try {
                audio.registerAudioDeviceCallback(headsetDeviceCallback, Handler(mainLooper))
                headsetDeviceCallbackRegistered = true
            } catch (failure: RuntimeException) {
                Log.w(TAG, "wake_headset_listener_unavailable", failure)
            }
        }
        ready = true
        val previous = preferencesJob
        preferencesJob = scope.launch {
            previous?.cancelAndJoin()
            while (ready && isActive && isSelected(this@LamiVoiceInteractionService)) {
                try {
                    coroutineScope {
                        // Some devices miss audio-mode or headset callbacks during a
                        // Bluetooth reconnect. Refresh the state while wake is enabled.
                        launch {
                            preferences.wakeWordConfigurationFlow.map { it.enabled }.distinctUntilChanged()
                                .collectLatest { enabled ->
                                    if (enabled) {
                                        while (isActive) {
                                            refreshAudioState()
                                            delay(AUDIO_STATE_REFRESH_MS)
                                        }
                                    }
                                }
                        }
                        observeStandby()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "wake_standby_observer_failed", failure)
                    WakeWordStandby.update(WakeWordStandbyStatus.MICROPHONE_UNAVAILABLE)
                }
                delay(RETRY_DELAY_MS)
            }
        }
    }

    private suspend fun observeStandby() {
        // Use the same busy state as the hardware-button entry points, rather than
        // treating an idle, visible LAMI screen as a microphone owner.
        val assistantBusy = combine(
            HeadsetVolumeAnnouncements.assistantWorkActiveFlow,
            IntegratedAssistantRequests.state.map { it.isBusy }.distinctUntilChanged(),
        ) { working, requested -> working || requested }
        val microphoneBusy = WakeWordStandby.interactiveMicrophoneUsers.map { it != 0 }.distinctUntilChanged()
        val playbackBusy = WakeWordStandby.playbackUsers.map { it != 0 }.distinctUntilChanged()
        val paused = combine(assistantBusy, microphoneBusy, playbackBusy, handoffInProgress, audioModeNormal) {
                working, capturing, playing, handingOff, normal ->
            working || capturing || playing || handingOff || !normal
        }.distinctUntilChanged()
        val recovery = SvaStandbyRecovery()
        var recoveryConfiguration: Pair<WakeWordConfiguration, Long>? = null
        val microphoneSelection = combine(
            preferences.liveConversationMicPreferenceFlow.distinctUntilChanged(),
            availableHeadsetId,
            BluetoothAssistStandbyService.standbyRunningFlow,
        ) { preference, headsetId, bluetoothButtonStandby ->
            selectWakeWordMicrophone(preference, headsetId, bluetoothButtonStandby)
        }.distinctUntilChanged()
        combine(preferences.wakeWordConfigurationFlow.distinctUntilChanged(), paused, SvaWakeWordStore.revision,
            microphoneSelection) { configuration, shouldPause, revision, microphone ->
            StandbyConfiguration(configuration, shouldPause, revision, microphone)
        }
            .collectLatest { (configuration, shouldPause, revision, microphone) ->
                val recoveryKey = configuration to revision
                if (recoveryConfiguration != recoveryKey) {
                    recovery.reset()
                    recoveryConfiguration = recoveryKey
                }
                when {
                    !configuration.enabled -> {
                        WakeWordStandby.discard()
                        WakeWordStandby.update(WakeWordStandbyStatus.OFF)
                    }
                    shouldPause -> WakeWordStandby.update(WakeWordStandbyStatus.PAUSED)
                    microphone.awaitingHeadset -> WakeWordStandby.update(WakeWordStandbyStatus.HEADSET_UNAVAILABLE)
                    else -> {
                        val phrase = try {
                            withContext(Dispatchers.Default) { JapaneseWakeWord.compile(configuration.phrase, configuration.reading) }
                        } catch (invalid: IllegalArgumentException) {
                            WakeWordStandby.update(WakeWordStandbyStatus.ERROR)
                            return@collectLatest
                        }
                        coroutineScope {
                            val connection = if (microphone.headsetDeviceId == null && SvaWakeWordStore.isEnabled(applicationContext)) {
                                launch(Dispatchers.IO) {
                                    SvaLocalShell.maintainAutomaticConnection(applicationContext) {
                                        hasMicrophonePermission(this@LamiVoiceInteractionService) && audio.mode == AudioManager.MODE_NORMAL
                                    }
                                }
                            } else null
                            try {
                                listen(phrase, recovery, microphone)
                            } finally {
                                connection?.cancel()
                            }
                        }
                    }
                }
            }
    }

    @SuppressLint("WakelockTimeout") // Explicitly enabled standby; released whenever recording stops.
    private suspend fun listen(phrase: JapaneseWakeWord, recovery: SvaStandbyRecovery,
        microphone: WakeWordMicrophoneSelection) {
        val audio = getSystemService(AudioManager::class.java)
        val power = getSystemService(PowerManager::class.java)
        val wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:WakeWord").apply {
            setReferenceCounted(false)
        }
        try {
            while (currentCoroutineContext().isActive && isSelected(this)) {
                if (!hasMicrophonePermission(this) || audio.mode != AudioManager.MODE_NORMAL) {
                    WakeWordStandby.update(WakeWordStandbyStatus.MICROPHONE_UNAVAILABLE)
                    endForeground()
                    delay(RETRY_DELAY_MS)
                    continue
                }
                try {
                    enterForeground(phrase.phrase)
                    WakeWordStandby.update(WakeWordStandbyStatus.PREPARING)
                    val detection = withContext(Dispatchers.IO) {
                        val listener = WakeWordListener(applicationContext, phrase)
                        val confirmed: suspend () -> Unit = {
                            withContext(Dispatchers.Main.immediate) {
                                if (ready && isSelected(this@LamiVoiceInteractionService) &&
                                    audio.mode == AudioManager.MODE_NORMAL && hasMicrophonePermission(this@LamiVoiceInteractionService) &&
                                    isAssistantInputUnlocked(this@LamiVoiceInteractionService)) {
                                    WakeWordStandby.confirmationFeedback(requestWakeHaptic(this@LamiVoiceInteractionService))
                                }
                            }
                        }
                        val dspRequested = SvaWakeWordStore.isEnabled(applicationContext)
                        // Keep recovery across voice input and reply playback. Consume a pending
                        // retry when starting a DSP attempt, including when its model is unavailable.
                        // A selected headset requires PCM from Android's communication input
                        // instead of the handset's hardware hotword detector.
                        val model = if (microphone.headsetDeviceId == null && dspRequested &&
                            SvaShellConnection.authorized(applicationContext) && recovery.beginDspAttempt(SystemClock.elapsedRealtime()))
                            SvaWakeWordStore.read(applicationContext, phrase) else null
                        if (model != null) {
                            // Preparation and rearming need to finish even with the screen off.
                            wakeLock.acquire()
                            try {
                                val detected = model.use {
                                    listener.awaitSvaDetection(
                                        it,
                                        SvaWakeWordStore.threshold(applicationContext),
                                        SvaWakeWordStore.reuseLoadedModel(applicationContext),
                                        recovery,
                                        onListening = { arm, rejectedRearmMillis ->
                                            WakeWordStandby.svaListening(arm, rejectedRearmMillis)
                                            if (wakeLock.isHeld) wakeLock.release()
                                        },
                                        onCaptureStarted = { capture ->
                                            // The DSP can listen while the application processor sleeps.
                                            // Hold the CPU awake only for the captured candidate and handoff.
                                            wakeLock.acquire()
                                            WakeWordStandby.svaCaptureStarted(capture.triggerElapsedMillis,
                                                capture.captureDelayMillis, capture.capturePreambleMillis,
                                                capture.keywordEndSamples, capture.confidence)
                                        },
                                        onConfirmed = confirmed,
                                    )
                                }
                                return@withContext detected
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                Log.w(TAG, "sva_fallback type=${failure.javaClass.simpleName}")
                                recovery.deferDsp(SystemClock.elapsedRealtime())
                                WakeWordStandby.svaFallback()
                            } catch (failure: LinkageError) {
                                Log.w(TAG, "sva_runtime_unavailable type=${failure.javaClass.simpleName}")
                                recovery.deferDsp(SystemClock.elapsedRealtime())
                                WakeWordStandby.svaFallback()
                            }
                            WakeWordStandby.update(WakeWordStandbyStatus.PREPARING)
                        }
                        currentCoroutineContext().ensureActive()
                        if (!wakeLock.isHeld) wakeLock.acquire()
                        if (microphone.headsetDeviceId != null) {
                            listenOnHeadset(listener, confirmed)
                        } else {
                            val retryWhenIdle = if (dspRequested && recovery.retryScheduled) {
                                { recovery.canUseDsp(SystemClock.elapsedRealtime()) && SvaShellConnection.authorized(applicationContext) }
                            } else null
                            listener.awaitDetection(
                                onListening = { WakeWordStandby.cpuListening(dspRequested) },
                                onConfirmed = confirmed,
                                retryWhenIdle = retryWhenIdle,
                            )
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (!isSelected(this)) return
                    if (detection == null) {
                        Log.i(TAG, "sva_retry_after_cpu_idle")
                        continue
                    }
                    if (!hasMicrophonePermission(this) || audio.mode != AudioManager.MODE_NORMAL || !isAssistantInputUnlocked(this)) continue
                    val ticket = WakeWordStandby.issue(detection)
                    scope.launch {
                        delay(15_000L)
                        WakeWordStandby.discard(ticket)
                    }
                    pauseForInvocation()
                    try {
                        val showFlags = if (assistantScreenCaptureAllowed(this) && shouldRequestAssistantScreen(detection.command))
                            ASSISTANT_SCREEN_SHOW_FLAGS else 0
                        showSession(Bundle().apply { putString(EXTRA_ASSISTANT_WAKE_INVOCATION, ticket) }, showFlags)
                    } catch (failure: RuntimeException) {
                        WakeWordStandby.discard(ticket)
                        releaseHandoff()
                        throw failure
                    }
                    Log.i(TAG, "wake_detected")
                    // A quick or failed invocation can finish before the combined
                    // busy-state flow observes the pause. Keep the listener loop alive.
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "wake_wait_failed type=${failure.javaClass.simpleName}")
                    if (failure is AudioCaptureException && failure.failure == AudioCaptureFailure.WORKER_TERMINATION_FAILED) {
                        WakeWordStandby.update(WakeWordStandbyStatus.ERROR)
                        return
                    }
                    WakeWordStandby.update(WakeWordStandbyStatus.MICROPHONE_UNAVAILABLE)
                } catch (failure: LinkageError) {
                    Log.e(TAG, "wake_native_runtime_unavailable", failure)
                    WakeWordStandby.update(WakeWordStandbyStatus.ERROR)
                    return
                } finally {
                    if (wakeLock.isHeld) wakeLock.release()
                    endForeground()
                }
                handoffInProgress.first { !it }
                delay(RETRY_DELAY_MS)
            }
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
            endForeground()
        }
    }

    private suspend fun listenOnHeadset(listener: WakeWordListener, onConfirmed: suspend () -> Unit): WakeWordDetection =
        WakeWordStandby.withStandbyCommunicationRoute {
            withContext(Dispatchers.Main.immediate) {
                // Leave the system audio mode available to real calls while standby
                // requests the communication input.
                val route = ChatLiveConversationAudioRoute.open(applicationContext, LiveConversationMicPreference.HEADSET,
                    manageCommunicationMode = false)
                try {
                    val status = withTimeoutOrNull(HEADSET_ROUTE_TIMEOUT_MS) {
                        route.status.first { it.canListen || it.error != null }
                    }
                    check(status?.canListen == true && status.headset) { "Headset microphone unavailable" }
                    Log.i(TAG, "wake_headset_route type=${status.bluetoothInputType}")
                    withContext(Dispatchers.IO) {
                        checkNotNull(listener.awaitDetection(
                            onListening = { WakeWordStandby.cpuListening(fallback = false, headset = true) },
                            onConfirmed = onConfirmed,
                            headset = true,
                            expectedBluetoothInputType = status.bluetoothInputType,
                        ))
                    }
                } finally {
                    route.close()
                }
            }
        }

    private fun refreshHeadsetSelection() {
        runCatching {
            selectLiveConversationOutput(audio.availableCommunicationDevices, audio.communicationDevice,
                LiveConversationMicPreference.HEADSET)?.id
        }.onSuccess { availableHeadsetId.value = it }
            .onFailure { Log.w(TAG, "wake_headset_query_failed", it) }
    }

    private fun refreshAudioState() {
        runCatching { audio.mode == AudioManager.MODE_NORMAL }
            .onSuccess { audioModeNormal.value = it }
            .onFailure { Log.w(TAG, "wake_audio_mode_query_failed", it) }
        refreshHeadsetSelection()
    }

    /** Both system gestures and detected words use the same existing assistant entry. */
    override fun onPrepareToShowSession(args: Bundle, flags: Int) {
        super.onPrepareToShowSession(args, flags)
        // A wake invocation has already paused standby before showSession.
        if (!args.containsKey(EXTRA_ASSISTANT_WAKE_INVOCATION)) {
            WakeWordStandby.discard()
            pauseForInvocation()
        }
    }

    override fun onShowSessionFailed(args: Bundle) {
        super.onShowSessionFailed(args)
        args.getString(EXTRA_ASSISTANT_WAKE_INVOCATION)?.let(WakeWordStandby::discard)
        releaseHandoff()
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        WakeWordStandby.discard()
        if (!isAssistantInputUnlocked(this)) return
        pauseForInvocation()
        AssistantLauncher.launchAssist(this)
    }

    private fun pauseForInvocation() {
        if (handoffInProgress.value && handoffJob?.isActive == true) return
        handoffInProgress.value = true
        handoffJob?.cancel()
        val previousId = IntegratedAssistantRequests.state.value.latestId
        handoffJob = scope.launch {
            // Once the existing assistant queue owns the request, its busy state
            // takes over. There is no fixed extra delay after command capture ends.
            withTimeoutOrNull(5_000L) {
                IntegratedAssistantRequests.state.first { it.isBusy || it.latestId != previousId }
            }
            handoffInProgress.value = false
        }
    }

    private fun releaseHandoff() {
        handoffJob?.cancel()
        handoffInProgress.value = false
    }

    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>) {
        super.dump(fd, writer, args)
        writer.println("WakeWord serviceReady=$ready observerActive=${preferencesJob?.isActive == true}")
        writer.println("WakeWord status=${WakeWordStandby.status.value}")
        writer.println("WakeWord backend=${WakeWordStandby.backend.value}")
        writer.println(WakeWordStandby.svaDiagnostics)
        writer.println(WakeWordStandby.verificationDiagnostics)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_LISTENING) {
            WakeWordStandby.discard()
            handoffInProgress.value = true
            scope.launch {
                try { withContext(NonCancellable) { preferences.disableWakeWord() } }
                catch (failure: Exception) {
                    Log.w(TAG, "wake_disable_failed", failure)
                    WakeWordStandby.update(WakeWordStandbyStatus.ERROR)
                }
                finally {
                    stopSelf(startId)
                    releaseHandoff()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun enterForeground(phrase: String) {
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "ラミィの呼びかけ待機", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, LamiVoiceInteractionService::class.java).setAction(ACTION_STOP_LISTENING),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(LamiNotificationIcons.smallIcon(this))
            .setContentTitle("ラミィが呼びかけを待っています")
            .setContentText(phrase)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "待機を停止", stop).build())
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        inForeground = true
    }

    private fun endForeground() {
        if (inForeground) {
            inForeground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    override fun onShutdown() {
        ready = false
        preferencesJob?.cancel()
        removeModeListener()
        releaseHandoff()
        WakeWordStandby.discard()
        endForeground()
        WakeWordStandby.update(WakeWordStandbyStatus.OFF)
        super.onShutdown()
    }

    override fun onDestroy() {
        ready = false
        removeModeListener()
        scope.cancel()
        WakeWordStandby.discard()
        endForeground()
        WakeWordStandby.update(WakeWordStandbyStatus.OFF)
        super.onDestroy()
    }

    private fun removeModeListener() {
        if (modeListenerRegistered) {
            modeListenerRegistered = false
            runCatching { audio.removeOnModeChangedListener(modeListener) }
        }
        if (headsetDeviceCallbackRegistered) {
            headsetDeviceCallbackRegistered = false
            runCatching { audio.unregisterAudioDeviceCallback(headsetDeviceCallback) }
        }
    }

    companion object {
        private const val TAG = "LamiWakeWord"
        private const val CHANNEL = "lami_wake_word"
        private const val NOTIFICATION_ID = 5301
        private const val ACTION_STOP_LISTENING = "io.github.ninbyo02.lami.assistant.STOP_WAKE_WORD"
        private const val RETRY_DELAY_MS = 1_000L
        private const val AUDIO_STATE_REFRESH_MS = 2_000L
        private const val HEADSET_ROUTE_TIMEOUT_MS = 6_000L

        fun isSelected(context: Context): Boolean = VoiceInteractionService.isActiveService(context,
            ComponentName(context, LamiVoiceInteractionService::class.java))

        internal fun hasMicrophonePermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
}
