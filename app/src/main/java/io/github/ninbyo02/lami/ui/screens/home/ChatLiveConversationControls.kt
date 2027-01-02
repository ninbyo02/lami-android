package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.skills.calendar.CalendarReadIntent
import io.github.ninbyo02.lami.skills.calendar.calendarReadIntent
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import io.github.ninbyo02.lami.ui.screens.settings.LiveReplyPreparationPreference
import io.github.ninbyo02.lami.ui.screens.settings.LiveTurnComparisonPreferences
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.LiveHaasAsrPreference
import io.github.ninbyo02.lami.asr.platform.haas.LamiHaasAsr
import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import io.github.ninbyo02.lami.tts.LiveConversationLatency
import io.github.ninbyo02.lami.tts.LiveVoiceOutput
import io.github.ninbyo02.lami.tts.withoutWebSearchSources
import io.github.ninbyo02.lami.laya.LayaChatTrial
import java.io.Closeable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

internal data class LiveCalendarReadControls(
    val request: CalendarReadingSession?,
    val onDeliver: (String) -> Unit,
    val onCancel: (String) -> Unit,
)

internal data class ChatLiveConversationConfig(
    val enabled: Boolean,
    val busy: Boolean,
    val microphone: LiveConversationMicPreference,
    val onQuestion: (List<ChatLiveCameraFrame>, String, LiveSpeechRequest) -> Boolean,
    val answer: String? = null,
    val speaking: Boolean = false,
    val turnError: String? = null,
    val readAloudUnavailable: Boolean = false,
    val backchannelVoice: LiveConversationSpeech? = null,
    val visualSearch: LiveVisualSearch? = null,
    val operationStatus: String? = null,
    val onInterrupt: (microphoneSpeechStartedAt: Long?) -> Boolean = { false },
    val continuation: () -> LiveSpeechContinuation? = { null },
    val memorySummary: String? = null,
    val onClearMemory: (() -> Unit)? = null,
    val latency: LiveConversationLatency? = null,
    val camera: LiveConversationCamera? = null,
    val cameraAvailable: Boolean = true,
    val onCameraChanged: (Boolean) -> Unit = {},
    val onCalendarQuestion: ((String, CalendarReadIntent, LiveSpeechTiming) -> Boolean)? = null,
    val remoteResult: InlineRemoteControlCardMetadata? = null,
    val onLeaveForRemote: (() -> Unit)? = null,
    val completedAddressedAnswer: LiveMemoryTurn? = null,
    val onResumeReading: (() -> Unit)? = null,
    val specificationDiscussion: Boolean = false,
    val backgroundSearchTurn: LiveMemoryTurn? = null,
    val onCancelBackgroundSearch: (LiveMemoryTurn) -> Unit = {},
    val prepareReply: ((String) -> PreparedLiveReply?)? = null,
    val calendarRead: LiveCalendarReadControls? = null,
    val captureSuspended: Boolean = false,
    val sesameClarificationPending: Boolean = false,
    val onLocalDeviceQuestion: ((String, LiveSpeechRequest) -> Boolean)? = null,
    val onLinkTestQuestion: ((String, LiveSpeechRequest) -> Boolean)? = null,
    val onSesameQuestion: ((String, LiveSpeechRequest) -> Boolean)? = null,
    val sesameResultContent: (@Composable () -> Unit)? = null,
    val showMuteMask: Boolean = false,
    val calendarSpeech: LiveCalendarSpeechControls? = null,
    val screenSessionId: Long? = null,
    val compactScreen: Boolean = false,
)

internal data class LiveCalendarSpeechControls(
    val result: CalendarSpeechResult,
    val confirmation: CalendarSpeechConfirmation?,
    val accepts: (String) -> Boolean,
    val onCommand: (String) -> Boolean,
    val onReadDetails: (() -> Unit)?,
)

private fun ChatLiveConversationConfig.isSearchStop(text: String, requireAddress: Boolean): Boolean =
    backgroundSearchTurn != null && (!requireAddress || liveSpeechHasAddress(text)) &&
        liveBackgroundSearchStopCommand(text, !busy && !speaking && backchannelVoice?.isSpeaking?.value != true)

private fun ChatLiveConversationConfig.acceptQuestion(
    frames: List<ChatLiveCameraFrame>,
    decision: LiveSpeechDecision,
    timing: LiveSpeechTiming,
    preparation: LiveReplyPreparation?,
    interruptedReading: Boolean,
): Boolean {
    val prepared = if (prepareReply != null && backgroundSearchTurn == null && screenSessionId == null &&
        camera?.enabled != true && frames.isEmpty()
    ) {
        preparation?.take(decision.text)
    } else null
    var accepted = false
    try {
        accepted = onQuestion(frames, decision.text, LiveSpeechRequest(timing, decision.address, prepared, interruptedReading))
        return accepted
    } finally {
        if (!accepted) prepared?.close()
    }
}

internal val LocalLiveSpeechRecognition = staticCompositionLocalOf<ChatLiveSpeechRecognition?> { null }

@Composable
internal fun ChatLiveConversationControls(
    config: ChatLiveConversationConfig,
    cameraReady: Boolean,
    framesAt: (Long, Long) -> List<ChatLiveCameraFrame>,
    recognition: ChatLiveSpeechRecognition? = null,
    retainIntentRuntime: (Context) -> Closeable? = LayaChatTrial::retainRouterRuntime,
) {
    val context = LocalContext.current
    val prepareReply by remember(context) { LiveReplyPreparationPreference(context) }.enabled.collectAsState(initial = false)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val screenShare = if (config.screenSessionId != null) ScreenConversationShare.state.collectAsState().value else null
    val resumed = if (config.screenSessionId == null) lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    else screenShare != null && screenShare.sessionId == config.screenSessionId && screenShare.inPip &&
        screenShare.projectionReady && lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val latestConfig by rememberUpdatedState(config)
    val latestFramesAt by rememberUpdatedState(framesAt)
    val preferences = remember(context) { SettingsPreferences(context.applicationContext) }
    val backchannelEnabled by preferences.liveConversationBackchannelFlow.collectAsState(initial = true)
    val characterAnimation by preferences.characterAnimationEnabledFlow.collectAsState(initial = true)
    val requireAddress by preferences.liveConversationRequireAddressFlow.collectAsState(initial = false)
    val followUpEnabled by preferences.liveConversationFollowUpFlow.collectAsState(initial = false)
    val showLatency by preferences.liveConversationLatencyFlow.collectAsState(initial = false)
    val comparisonPreferences = remember(context) { LiveTurnComparisonPreferences(context) }
    val turnComparisonEnabled by comparisonPreferences.enabled.collectAsState(initial = false)
    val smartTurnWaiting by comparisonPreferences.smartTurnWaiting.collectAsState(initial = true)
    val smartTurnEarlyEnd by comparisonPreferences.smartTurnEarlyEnd.collectAsState(initial = false)
    val latestRequireAddress by rememberUpdatedState(requireAddress)
    val scope = rememberCoroutineScope()
    val recognitionOverride = recognition ?: LocalLiveSpeechRecognition.current
    val haasPreference by remember(context) { LiveHaasAsrPreference(context) }.enabled.collectAsState(initial = null)
    val haasEnabled = haasPreference == true
    val haasInstalled = remember(context, resumed, haasEnabled) { haasEnabled && LamiHaasAsr.installed(context) }
    // Keep a bounded fallback for this session after reconnecting the HAAS process has failed.
    var haasFailed by remember(context, config.enabled, haasEnabled) { mutableStateOf(false) }
    var repeatAfterSpeechFailure by remember(context, config.enabled) { mutableStateOf(false) }
    // A PiP transition may briefly pause the activity while the screen session remains active.
    val useHaas = haasInstalled && !haasFailed && (resumed || config.screenSessionId != null) &&
        config.enabled && recognitionOverride == null
    val haasRecognition = remember(context, useHaas) {
        if (useHaas) HaasLiveSpeechRecognition(context.applicationContext) else null
    }
    DisposableEffect(haasRecognition) { onDispose { haasRecognition?.close() } }
    val runSmartTurn = (turnComparisonEnabled || smartTurnWaiting || smartTurnEarlyEnd) &&
        resumed && config.enabled && haasPreference != null && recognitionOverride == null && haasRecognition == null
    val comparison = remember(context, scope, runSmartTurn) {
        if (runSmartTurn) LiveTurnComparison(context.assets, scope) else null
    }
    DisposableEffect(comparison) { onDispose { comparison?.close() } }
    val recognizer = recognitionOverride ?: remember(context, comparison, smartTurnWaiting, smartTurnEarlyEnd, requireAddress, haasRecognition) {
        ChatLiveSpeechRecognition { callbacks ->
            ChatLiveSpeechRecognizer.recognizeWithComparison(context, callbacks.onListening, callbacks.onSpeechStart,
                callbacks.onSpeechEnd, callbacks.onPartialTranscript, callbacks.audioFeedback,
                comparison = comparison,
                vocabulary = if (requireAddress) listOf("ラミィ") else emptyList(),
                useSmartTurnWaiting = smartTurnWaiting,
                preferAddressedSpeech = requireAddress,
                localRecognition = haasRecognition,
                mayEndEarly = {
                    val current = latestConfig
                    smartTurnEarlyEnd && current.enabled && current.screenSessionId == null && current.camera?.enabled != true &&
                        current.backgroundSearchTurn == null
                },
                mayCompare = {
                    val current = latestConfig
                    !current.busy && !current.speaking && current.backchannelVoice?.isSpeaking?.value != true &&
                        current.camera?.spokenNotice == null && current.visualSearch?.spokenProgress == null
                },
            )
        }
    }
    var reactionSerial by remember { mutableStateOf(0L) }
    var reactionPhrase by remember { mutableStateOf<String?>(null) }
    val voice = config.backchannelVoice
    val backchannels = remember(scope, voice, backchannelEnabled) {
        LiveConversationBackchannelController(
            scope = scope,
            clock = SystemClock::elapsedRealtime,
            prepare = { voice?.prepareBackchannel(it) },
            play = { voice?.playBackchannel(it) },
            onReaction = {
                reactionPhrase = it.phrase
                reactionSerial++
            },
        )
    }
    DisposableEffect(backchannels) { onDispose { backchannels.close() } }
    val permission = Manifest.permission.RECORD_AUDIO
    fun hasPermission() = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    var microphoneGranted by remember(context) { mutableStateOf(hasPermission()) }
    var permissionRequested by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        microphoneGranted = it
    }
    LaunchedEffect(resumed, config.enabled, microphoneGranted) {
        if (resumed && config.screenSessionId == null && config.enabled && !microphoneGranted && !permissionRequested) {
            permissionRequested = true
            launcher.launch(permission)
        }
    }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) microphoneGranted = hasPermission()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    var audioRoute by remember { mutableStateOf<ChatLiveConversationAudioRoute?>(null) }
    val audioActive = resumed && config.enabled && microphoneGranted
    // HAAS can decode residual speaker echo into unrelated words even when Android
    // reports AEC as enabled. A screen conversation needs a clean next utterance.
    val speakerDuplexEnabled = !useHaas || config.screenSessionId == null
    DisposableEffect(context, audioActive, retainIntentRuntime) {
        val retained = if (audioActive) retainIntentRuntime(context) else null
        onDispose { retained?.close() }
    }
    LaunchedEffect(context, config.microphone, audioActive, speakerDuplexEnabled) {
        if (!audioActive) return@LaunchedEffect
        WakeWordStandby.acquireInteractiveCommunicationRoute().use {
            val route = ChatLiveConversationAudioRoute.open(context, config.microphone,
                useVoiceRecognitionOnPhone = !speakerDuplexEnabled)
            audioRoute = route
            try {
                awaitCancellation()
            } finally {
                audioRoute = null
                route.close()
            }
        }
    }
    val routeStatus = audioRoute?.status?.collectAsState()?.value
    val pauseHaasSpeakerCapture = !speakerDuplexEnabled && routeStatus?.headset != true
    val speakerReplyActive = pauseHaasSpeakerCapture && config.speaking
    var speakerReplySettling by remember(pauseHaasSpeakerCapture) { mutableStateOf(false) }
    LaunchedEffect(speakerReplyActive) {
        if (speakerReplyActive) {
            speakerReplySettling = true
        } else if (speakerReplySettling) {
            // Android can retain voice-communication audio policy for about
            // 500 ms after the speaker track drains. Reopen the microphone
            // after that release, as well as the acoustic playback tail.
            delay(850)
            speakerReplySettling = false
        }
    }
    var echoCancellationReady by remember(audioRoute, backchannels) { mutableStateOf(false) }
    val backchannelSpeechAllowed = !config.captureSuspended && !config.busy && backchannelEnabled && voice != null &&
        (routeStatus?.headset == true || echoCancellationReady)
    SideEffect {
        backchannels.speechAllowed = backchannelSpeechAllowed
    }
    var capturePhase by remember { mutableStateOf(LiveSpeechCapturePhase.WAITING) }
    var captureNotice by remember { mutableStateOf<String?>(null) }
    var recognitionError by remember(audioRoute, routeStatus?.canListen, routeStatus?.preferredCaptureDevice?.id) {
        mutableStateOf<String?>(null)
    }
    var lastQuestion by remember { mutableStateOf<String?>(null) }
    var recognitionRestart by remember { mutableStateOf(0) }
    var awaitingTurn by remember { mutableStateOf(false) }
    val mayListen = audioActive && !config.captureSuspended && (recognitionOverride != null || haasPreference != null) &&
        routeStatus?.canListen == true && !speakerReplyActive && !speakerReplySettling &&
        recognitionError == null
    var microphoneStarted by remember(audioRoute, routeStatus?.preferredCaptureDevice?.id, mayListen) { mutableStateOf(false) }
    val followUpMode = requireAddress && followUpEnabled
    val followUp = remember(followUpMode, mayListen, audioRoute, routeStatus?.label, backchannels, recognizer, recognitionRestart) {
        if (followUpMode && mayListen) LiveConversationFollowUp(SystemClock::elapsedRealtime, config.completedAddressedAnswer) else null
    }
    var followUpAddressHint by remember(followUp) { mutableStateOf<LiveFollowUpRecognitionOutcome?>(null) }
    var followUpStats by remember(config.enabled, followUpMode) { mutableStateOf(LiveFollowUpRecognitionStats()) }
    var showFollowUpStats by remember(config.enabled, followUpMode) { mutableStateOf(false) }
    SideEffect {
        followUp?.observe(config.completedAddressedAnswer, ready = !config.busy && !config.speaking &&
            voice?.isSpeaking?.value != true && config.turnError == null && config.camera?.spokenNotice == null &&
            config.visualSearch?.spokenProgress == null)
    }
    val visualSearch = config.visualSearch
    val progressRequest = visualSearch?.progressRequest
    LaunchedEffect(visualSearch, progressRequest, voice, mayListen, audioRoute, routeStatus?.label, config.speaking) {
        if (visualSearch != null && progressRequest != null) {
            visualSearch.speakProgress(progressRequest, voice.takeIf { mayListen && !config.speaking }) {
                val current = latestConfig
                current.enabled && current.visualSearch === visualSearch && current.backchannelVoice === voice &&
                    ScreenConversationShare.isVoiceActive(current.screenSessionId, lifecycle.currentState) &&
                    !current.speaking && voice?.isSpeaking?.value != true &&
                    (!current.busy || current.backgroundSearchTurn == null) &&
                    current.camera?.spokenNotice == null && capturePhase == LiveSpeechCapturePhase.WAITING &&
                    (routeStatus?.headset == true || echoCancellationReady)
            }
        }
    }
    LaunchedEffect(mayListen, audioRoute, routeStatus?.label, routeStatus?.preferredCaptureDevice?.id,
        backchannels, recognizer, recognitionRestart, followUp, visualSearch, prepareReply) {
        if (!mayListen) return@LaunchedEffect
        val recovery = LiveSpeechRecovery()
        val speaker = followUp?.let { LiveConversationSpeaker(context.assets) }
        val followUpRecognizer = followUp?.let { LiveFollowUpRecognizer(context.assets) }
        var replyPreparation: LiveReplyPreparation? = null
        try {
            while (true) {
                replyPreparation?.close()
                replyPreparation = if (prepareReply && latestConfig.screenSessionId == null) LiveReplyPreparation(this) { text ->
                    latestConfig.prepareReply?.invoke(text)
                } else null
                var captureCamera = latestConfig.camera
                var cameraEpoch = captureCamera?.epoch
                var searchAtSpeechStart = latestConfig.backgroundSearchTurn
                var calendarAtSpeechStart = latestConfig.calendarRead?.request?.id
                var calendarSpeechAtStart = latestConfig.calendarSpeech?.result
                var calendarConfirmationAtSpeechStart: CalendarSpeechConfirmation? = null
                var utteranceStarted = false
                var interruptedReading = false
                microphoneStarted = false
                capturePhase = LiveSpeechCapturePhase.WAITING
                captureNotice = null
                visualSearch?.speechInProgress = false
                val captured = LiveConversationSpeechCapture(
                    recognition = recognizer,
                    current = {
                        val current = latestConfig
                        val progress = current.visualSearch?.spokenProgress
                        val playback = current.backchannelVoice?.playbackState
                        val output = playback?.value?.output
                        val readingReply = if (playback == null) current.speaking
                            else output == LiveVoiceOutput.PCM_REPLY || output == LiveVoiceOutput.ANDROID_REPLY
                        LiveSpeechReplyState(current.busy, current.speaking || current.backchannelVoice?.isSpeaking?.value == true ||
                            current.camera?.spokenNotice != null || progress != null,
                            listOfNotNull(current.answer, current.camera?.notice, liveCameraNoticeEchoText(current.camera?.spokenNotice),
                                progress).joinToString("\n"), readingReply = readingReply)
                    },
                    interrupt = { speechAt ->
                        val current = latestConfig
                        val pcmReply = current.backchannelVoice?.playbackState?.value?.output == LiveVoiceOutput.PCM_REPLY
                        current.onInterrupt(speechAt).also { stopped ->
                            if (stopped) {
                                interruptedReading = pcmReply
                                followUp?.close()
                            }
                        }
                    },
                    framesAt = { start, end ->
                        if (captureCamera === latestConfig.camera && cameraEpoch == captureCamera?.epoch)
                            latestFramesAt(start, end) else emptyList()
                    },
                    includeFollowUpFrames = latestConfig.screenSessionId != null,
                    backchannels = backchannels,
                    backchannelEnabled = backchannelEnabled,
                    headset = { routeStatus?.headset == true },
                    // A lock clarification must retain the ordinary wake-word and speaker checks.
                    requireAddress = { latestRequireAddress },
                    clock = SystemClock::elapsedRealtime,
                    status = { phase ->
                        microphoneStarted = true
                        // One microphone session may span many button presses before
                        // the user starts talking. Own the image generation at speech
                        // onset, not at recognizer creation.
                        if (phase == LiveSpeechCapturePhase.HEARING && !utteranceStarted) {
                            utteranceStarted = true
                            repeatAfterSpeechFailure = false
                            captureCamera = latestConfig.camera
                            cameraEpoch = captureCamera?.epoch
                            searchAtSpeechStart = latestConfig.backgroundSearchTurn
                            calendarAtSpeechStart = latestConfig.calendarRead?.request?.id
                            calendarSpeechAtStart = latestConfig.calendarSpeech?.result
                            calendarConfirmationAtSpeechStart = latestConfig.calendarSpeech?.confirmation
                                ?.takeUnless { latestConfig.speaking || latestConfig.backchannelVoice?.isSpeaking?.value == true }
                            latestConfig.visualSearch?.cancelProgress()
                        }
                        if (phase != LiveSpeechCapturePhase.WAITING) visualSearch?.speechInProgress = true
                        capturePhase = phase; captureNotice = null
                    },
                    echoReady = { echoCancellationReady = it },
                    continuation = { latestConfig.continuation() },
                    appControl = { text ->
                        val current = latestConfig
                        (!latestRequireAddress || liveSpeechHasAddress(text)) &&
                            (current.camera?.acceptsControl(text, SystemClock.elapsedRealtime()) == true ||
                                current.onResumeReading != null && liveReadingResumeCommand(text) ||
                                current.calendarRead != null && liveCalendarReadStopCommand(text) ||
                                current.isSearchStop(text, latestRequireAddress))
                    },
                    followUp = followUp,
                    replyPreparation = replyPreparation,
                    speakerVerification = speaker,
                    recognizeSeparated = followUpRecognizer?.let { it::recognize },
                    speakerDuplexEnabled = speakerDuplexEnabled,
                    preferredCaptureDevice = routeStatus?.preferredCaptureDevice,
                ).recognize()
                currentCoroutineContext().ensureActive()
                captured.followUpRecognition?.let { event ->
                    followUpStats = followUpStats.record(event)
                    if (captured.needsAddress) followUpAddressHint = event.outcome
                }
                when (val result = captured.speech) {
                    is ChatLiveSpeechResult.Recognized -> {
                        recovery.recovered()
                        val decision = checkNotNull(captured.decision)
                        if (decision.intent != LiveSpeechIntent.IGNORE && liveSpeechHasAddress(result.text)) followUpAddressHint = null
                        val configAtDelivery = latestConfig
                        val calendarSpeech = configAtDelivery.calendarSpeech
                        val calendarCommand = result.text.trim().replaceFirst(LIVE_SPEECH_ADDRESS, "")
                        val confirmationAtStart = calendarConfirmationAtSpeechStart
                            ?.takeIf { calendarSpeech?.confirmation === it }
                        if (calendarSpeech != null && calendarSpeech.result === calendarSpeechAtStart && calendarSpeech.accepts(calendarCommand) &&
                            !captured.continued && !captured.needsAddress && !configAtDelivery.captureSuspended &&
                            (!latestRequireAddress || liveSpeechHasAddress(result.text) || decision.address == LiveSpeechAddress.FOLLOW_UP) &&
                            (decision.intent == LiveSpeechIntent.REQUEST || confirmationAtStart != null &&
                                (decision.intent == LiveSpeechIntent.BACKCHANNEL || decision.intent == LiveSpeechIntent.STOP)) &&
                            (calendarSpeech.confirmation == null || confirmationAtStart != null ||
                                io.github.ninbyo02.lami.skills.calendar.isCalendarSpeechFollowUp(calendarCommand)) &&
                            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && calendarSpeech.onCommand(calendarCommand)
                        ) {
                            replyPreparation?.close()
                            followUp?.close()
                            lastQuestion = calendarCommand
                            continue
                        }
                        // Only a completed recognition reaches this hook. Never route a partial,
                        // generated reply, corrected history, or camera description into a lock action.
                        if (shouldOfferSesameFinalSpeech(
                                intent = decision.intent,
                                hasAddress = liveSpeechHasAddress(result.text) || decision.address == LiveSpeechAddress.FOLLOW_UP,
                                requiresAddress = latestRequireAddress,
                                pendingClarification = configAtDelivery.sesameClarificationPending,
                                needsAddress = captured.needsAddress,
                                continued = captured.continued,
                                suspended = configAtDelivery.captureSuspended,
                            ) && ScreenConversationShare.isVoiceActive(configAtDelivery.screenSessionId, lifecycle.currentState) &&
                            (configAtDelivery.onLocalDeviceQuestion?.invoke(
                                result.text, LiveSpeechRequest(captured.timing, decision.address),
                            ) == true || configAtDelivery.onLinkTestQuestion?.invoke(
                                result.text, LiveSpeechRequest(captured.timing, decision.address),
                            ) == true || configAtDelivery.onSesameQuestion?.invoke(
                                result.text, LiveSpeechRequest(captured.timing, decision.address),
                            ) == true)
                        ) {
                            replyPreparation?.close()
                            followUp?.close()
                            lastQuestion = result.text
                            awaitingTurn = true
                            try { awaitLiveConversationTurnAcknowledgment(current = { latestConfig }) }
                            finally { awaitingTurn = false }
                            continue
                        }
                        val calendarRead = configAtDelivery.calendarRead
                        if (calendarRead != null && decision.intent != LiveSpeechIntent.IGNORE &&
                            (!latestRequireAddress || liveSpeechHasAddress(result.text)) &&
                            liveCalendarReadStopCommand(result.text)
                        ) {
                            calendarAtSpeechStart?.let(calendarRead.onCancel)
                            continue
                        }
                        val searchToStop = searchAtSpeechStart
                        if (searchToStop != null && decision.intent != LiveSpeechIntent.IGNORE &&
                            configAtDelivery.isSearchStop(result.text, latestRequireAddress)) {
                            configAtDelivery.onCancelBackgroundSearch(searchToStop)
                            continue
                        }
                        val resumeReading = latestConfig.onResumeReading
                        if (resumeReading != null && decision.intent == LiveSpeechIntent.REQUEST &&
                            (!latestRequireAddress || liveSpeechHasAddress(result.text)) && liveReadingResumeCommand(result.text)
                        ) {
                            followUp?.close()
                            resumeReading()
                            continue
                        }
                        val camera = latestConfig.camera
                        val cameraChanged = captureCamera !== camera || cameraEpoch != camera?.epoch
                        val controlText = decision.text.ifBlank { result.text }
                        if (camera != null && decision.intent != LiveSpeechIntent.IGNORE &&
                            (!latestRequireAddress || liveSpeechHasAddress(result.text)) &&
                            camera.acceptsControl(controlText, SystemClock.elapsedRealtime())) {
                            // A late command captured before a button press must not undo it.
                            if (cameraChanged) continue
                            followUp?.close()
                            val command = liveCameraVoiceCommand(controlText)
                            val requested = command?.enabled ?: camera.confirmation(controlText, SystemClock.elapsedRealtime())
                            val announce = !latestConfig.busy && !latestConfig.speaking
                            if (requested == null) camera.ask(SystemClock.elapsedRealtime(), announce)
                            else if (requested && !latestConfig.cameraAvailable) camera.reject("このモデルではカメラ入力を使えません。音声のみで続けます。", announce)
                            else {
                                camera.request(requested, announce); latestConfig.onCameraChanged(requested)
                                if (!requested && command?.continueTalking == true && latestConfig.busy)
                                    latestConfig.onQuestion(emptyList(), "さっきの説明の続きをお願い", LiveSpeechRequest(captured.timing))
                            }
                            continue
                        }
                        if (captured.continued) {
                            lastQuestion = decision.text
                            continue
                        }
                        if (decision.intent != LiveSpeechIntent.REQUEST) continue
                        if (configAtDelivery.backgroundSearchTurn != null && isLiveUserBackchannel(liveSpeechWords(decision.text))) continue
                        followUp?.close()
                        val current = latestConfig
                        val conversational = decision.address == LiveSpeechAddress.FOLLOW_UP
                        val calendarIntent = if (conversational) null else current.onCalendarQuestion?.let { calendarReadIntent(decision.text) }
                        val screenShared = current.screenSessionId != null
                        val needsFrames = (!conversational || screenShared) && calendarIntent == null &&
                            !isStandaloneLiveGreeting(decision.text) && (screenShared || camera?.enabled != false)
                        if (needsFrames && cameraChanged) {
                            captureNotice = "カメラを切り替えました。画像については、もう一度話してください。"
                            delay(600)
                            continue
                        }
                        val frames = if (!needsFrames) emptyList() else if (screenShared && captured.frames.isEmpty()) {
                            val now = SystemClock.elapsedRealtime()
                            latestFramesAt(now, now)
                        } else captured.frames
                        if (needsFrames && frames.isEmpty() && !screenShared) {
                            captureNotice = "映像を取得できませんでした。「音声だけにして」と話すか、カメラをオフにしてください。"
                            delay(600)
                        } else {
                            val accepted = current.enabled && ScreenConversationShare.isVoiceActive(current.screenSessionId, lifecycle.currentState) &&
                                if (calendarIntent != null) {
                                    current.onCalendarQuestion?.invoke(decision.text, calendarIntent, captured.timing) == true
                                } else current.acceptQuestion(frames, decision, captured.timing, replyPreparation, interruptedReading)
                            replyPreparation?.close()
                            if (!accepted) {
                                captureNotice = "発話を受け付けられませんでした。もう一度話してください。"
                                delay(900)
                                continue
                            }
                            lastQuestion = decision.text
                            awaitingTurn = true
                            val acknowledged = try {
                                awaitLiveConversationTurnAcknowledgment(
                                    current.backgroundSearchTurn, current.calendarRead?.request?.id,
                                ) { latestConfig }
                            } finally {
                                awaitingTurn = false
                            }
                            if (!acknowledged) {
                                captureNotice = "質問の開始を確認できませんでした。もう一度話してください。"
                                delay(900)
                            }
                        }
                    }
                    ChatLiveSpeechResult.NoSpeech -> { recovery.recovered(); delay(400) }
                    ChatLiveSpeechResult.Unavailable -> {
                        echoCancellationReady = false
                        recognitionError = "端末内の日本語音声認識を利用できません。端末の音声認識設定を確認してください。"
                        return@LaunchedEffect
                    }
                    is ChatLiveSpeechResult.Failed -> {
                        if (result.ambiguousIntent) {
                            replyPreparation?.close()
                            followUp?.close()
                            capturePhase = LiveSpeechCapturePhase.WAITING
                            captureNotice = result.message
                            delay(1_800)
                            continue
                        }
                        echoCancellationReady = false
                        if (utteranceStarted) repeatAfterSpeechFailure = true
                        if (haasRecognition != null && result.backendUnavailable) {
                            haasFailed = true
                            return@LaunchedEffect
                        }
                        val retryDelay = recovery.nextDelay(result)
                        if (retryDelay != null) {
                            capturePhase = LiveSpeechCapturePhase.WAITING
                            captureNotice = "聞き取りを再開しています…"
                            delay(retryDelay)
                            continue
                        }
                        recognitionError = result.message
                        return@LaunchedEffect
                    }
                }
            }
        } finally {
            replyPreparation?.close()
            visualSearch?.speechInProgress = false
            withContext(NonCancellable) {
                if (followUpRecognizer != null) withContext(Dispatchers.Default) { followUpRecognizer.close() }
                speaker?.close()
                backchannels.finishAndJoin()
            }
        }
    }

    val spokenProgress = visualSearch?.spokenProgress
    val playback = voice?.playbackState
    val output = remember(playback) { playback?.map { it.output }?.distinctUntilChanged() }
        ?.collectAsState(initial = null)?.value
    fun calendarCanSpeak(current: ChatLiveConversationConfig): Boolean =
        current.enabled && capturePhase == LiveSpeechCapturePhase.WAITING && !awaitingTurn &&
            !current.busy && !current.speaking && current.backchannelVoice?.isSpeaking?.value != true &&
            current.backchannelVoice?.playbackState?.value?.output == null &&
            current.camera?.spokenNotice == null && current.visualSearch?.spokenProgress == null &&
            current.visualSearch?.speechInProgress != true

    val calendarRequest = config.calendarRead?.request
    val calendarReadyId = calendarRequest?.takeIf { it.stage == CalendarReadingStage.READY }?.id
    val calendarAtRest = resumed && output == null && calendarCanSpeak(config)
    LaunchedEffect(calendarReadyId, calendarAtRest) {
        if (calendarReadyId != null && calendarAtRest &&
            ScreenConversationShare.isVoiceActive(latestConfig.screenSessionId, lifecycle.currentState) &&
            calendarCanSpeak(latestConfig)
        ) {
            latestConfig.calendarRead?.takeIf { it.request?.id == calendarReadyId }?.onDeliver?.invoke(calendarReadyId)
        }
    }
    val preparingVoice = config.speaking && playback != null && output != LiveVoiceOutput.PCM_REPLY &&
        output != LiveVoiceOutput.ANDROID_REPLY
    val speakingNow = if (playback == null) config.speaking || spokenProgress != null else when (output) {
        LiveVoiceOutput.PCM_REPLY, LiveVoiceOutput.ANDROID_REPLY -> true
        LiveVoiceOutput.CUE -> spokenProgress != null || config.camera?.spokenNotice != null
        null -> false
    }
    val status = when {
        !config.enabled -> "会話に使うモデルを選択してください。"
        !microphoneGranted -> "ライブ会話にはマイクの許可が必要です。"
        recognitionError != null -> recognitionError
        spokenProgress != null -> spokenProgress
        speakingNow -> "読み上げ中…"
        preparingVoice -> "音声を準備中…"
        config.busy || awaitingTurn -> config.operationStatus ?:
            config.visualSearch?.statusTitle?.takeIf { config.backgroundSearchTurn == null } ?: "回答中…"
        config.screenSessionId != null && !resumed -> "画面共有は一時停止中"
        config.screenSessionId != null && !cameraReady -> "画面を取得中…"
        config.screenSessionId == null && config.camera?.enabled != false && !cameraReady ->
            config.camera?.error ?: "カメラを準備中…（声でオフにできます）"
        speakerReplySettling -> "マイクを準備中…"
        routeStatus?.canListen != true -> routeStatus?.error ?: "マイクを準備中…"
        mayListen && !microphoneStarted && captureNotice == null -> "マイクを準備中…"
        else -> captureNotice ?: if (repeatAfterSpeechFailure && capturePhase == LiveSpeechCapturePhase.WAITING) {
            "先ほどの発話をもう一度お願いします。"
        } else capturePhase.label
    }
    val avatarPhase = liveConversationAvatarPhase(
        enabled = config.enabled,
        foreground = resumed,
        microphoneGranted = microphoneGranted,
        recognitionFailed = recognitionError != null,
        speaking = speakingNow,
        responding = config.busy || awaitingTurn || preparingVoice,
        // Missing output audio is a warning; listening and visual backchannels still work.
        turnFailed = config.turnError != null,
        cameraPreparing = config.camera?.enabled != false && !cameraReady,
        cameraFailed = config.screenSessionId == null && config.camera?.enabled != false && !cameraReady && config.camera?.error != null,
        routeReady = routeStatus?.canListen == true && microphoneStarted,
        routeFailed = routeStatus?.canListen == false && routeStatus.error != null,
        capture = capturePhase,
    )
    if (config.compactScreen) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LiveConversationListeningAvatar(
                reactionSerial = reactionSerial,
                phrase = reactionPhrase,
                phase = avatarPhase,
                backchannelEnabled = backchannelEnabled,
                animationsEnabled = characterAnimation && resumed,
                playback = playback,
                output = output,
                preparingVoice = preparingVoice,
                showMuteMask = config.showMuteMask,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(if (screenShare?.textReady == true) "画面共有・文字" else "画面共有", style = MaterialTheme.typography.labelSmall)
                Text(status ?: "会話中", style = MaterialTheme.typography.bodySmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("chat-live-conversation-status"))
                if (haasFailed) Text("端末標準音声認識に切替", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                if (config.readAloudUnavailable) {
                    Text("読み上げ音声なし", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                } else if (requireAddress && !config.busy && !speakingNow) {
                    Text("「ラミィ」と呼びかける", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
            }
        }
        return
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (config.specificationDiscussion) {
            Text("PC作業の仕様相談", style = MaterialTheme.typography.labelMedium)
        }
        if (routeStatus != null) {
            Text(
                "音声経路　${routeStatus.label}",
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("chat-live-conversation-microphone"),
            )
        }
        if (config.enabled && recognitionOverride == null && haasPreference != null) {
            val recognizerLabel = when {
                haasFailed -> "音声認識　端末標準（Haasから切替）"
                haasEnabled && !haasInstalled -> "音声認識　端末標準（Haasモデル未配置）"
                useHaas -> "音声認識　Haas-ja-v1.0"
                else -> "音声認識　端末標準"
            }
            Text(recognizerLabel, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("live-conversation-recognizer"))
        }
        status?.let {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LiveConversationListeningAvatar(
                    reactionSerial = reactionSerial,
                    phrase = reactionPhrase,
                    phase = avatarPhase,
                    backchannelEnabled = backchannelEnabled,
                    animationsEnabled = characterAnimation && resumed,
                    playback = playback,
                    output = output,
                    preparingVoice = preparingVoice,
                    showMuteMask = config.showMuteMask,
                )
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("chat-live-conversation-status")
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        if (config.enabled && (config.busy || config.speaking)) {
            TextButton(onClick = {
                if (config.onInterrupt(null)) {
                    recognitionRestart++
                    recognitionError = null
                }
            }, modifier = Modifier.testTag("chat-live-conversation-interrupt")) { Text("返答を止める") }
        }
        config.backgroundSearchTurn?.takeIf { visualSearch?.web?.busy != true }?.let { search ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (visualSearch?.stage == LiveVisualSearchStage.ANSWERING) "検索結果の案内待ち" else "ウェブ検索中",
                    style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { config.onCancelBackgroundSearch(search) },
                    modifier = Modifier.testTag("live-background-search-cancel")) { Text("検索を中止") }
            }
        }
        if (calendarRequest != null) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("live-calendar-read")) {
                Text(when (calendarRequest.stage) {
                    CalendarReadingStage.READING -> "Googleカレンダーの予定を確認中"
                    CalendarReadingStage.SUBMITTING_TASK -> "予定の照会をタスクに登録中"
                    CalendarReadingStage.PERMISSION -> "カレンダーの読み取り許可を確認中"
                    CalendarReadingStage.READY -> "予定の案内待ち"
                }, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { config.calendarRead.onCancel(calendarRequest.id) },
                    modifier = Modifier.testTag("live-calendar-read-cancel")) { Text("予定確認を中止") }
            }
        }
        if (config.enabled && requireAddress) {
            val addressHint = when (followUpAddressHint) {
                LiveFollowUpRecognitionOutcome.SPEAKER_MISSED ->
                    "声を確認できませんでした。「ラミィ」と呼びかけて、もう一度話してください。"
                LiveFollowUpRecognitionOutcome.TRANSCRIPT_MISSED, LiveFollowUpRecognitionOutcome.RETRY_UNAVAILABLE ->
                    "言葉を聞き取れませんでした。「ラミィ」と呼びかけて、もう一度話してください。"
                else -> if (followUpMode) "「ラミィ」と呼びかけて話します。返答の直後は、同じ方が「もう少し短く」などで続けられます。"
                    else "「ラミィ」と呼びかけてから話してください。"
            }
            Text(addressHint, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (followUpMode) {
                TextButton(onClick = { showFollowUpStats = !showFollowUpStats },
                    modifier = Modifier.testTag("live-follow-up-recognition-details")) {
                    Text(if (showFollowUpStats) "聞き取りの内訳を閉じる" else "聞き取りの内訳")
                }
                if (showFollowUpStats) {
                    Column(modifier = Modifier.testTag("live-follow-up-recognition-stats")) {
                        Text("分離した声の再認識 ${followUpStats.retries}回・聞き取れた回数 ${followUpStats.recovered}回",
                            style = MaterialTheme.typography.labelSmall)
                        Text("文字起こしで見送り ${followUpStats.transcriptMisses}件・話者判定で見送り ${followUpStats.speakerMisses}件",
                            style = MaterialTheme.typography.labelSmall)
                        if (followUpStats.unavailable > 0) {
                            Text("再認識を利用できなかった回数 ${followUpStats.unavailable}回", style = MaterialTheme.typography.labelSmall)
                        }
                        followUpStats.last?.let { Text("直近の結果　${it.label}", style = MaterialTheme.typography.labelSmall) }
                    }
                }
            }
        }
        if (config.speaking && routeStatus?.headset != true && !echoCancellationReady) {
            Text("続けて話すときは「返答を止める」を押してください。", style = MaterialTheme.typography.labelSmall)
        } else if (config.enabled && config.visualSearch?.acceptsConditions == true && recognitionError == null) {
            Text(if (config.backgroundSearchTurn != null) "検索中も質問や条件の変更ができます。"
                else "検索中も「いま何を調べてる？」「予算は1万円まで」と話せます。", style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("live-search-refinement-hint"))
        } else if (config.enabled && config.busy && recognitionError == null) {
            Text(if (followUpMode) "「ラミィ、待って」で返答を止めます。"
                else "「うん」では続け、「待って」で返答を止めます。", style = MaterialTheme.typography.labelSmall)
        }
        config.visualSearch?.let {
            if (it.conditions.isNotEmpty() || it.refinementCount > 0) {
                val label = if (it.refinementCount > 0) "更新した検索条件" else "検索条件"
                Text("$label：${liveSearchConditionSummary(it.conditions).ifEmpty { "追加指定なし" }}", style = MaterialTheme.typography.labelMedium,
                    maxLines = 3, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("live-search-conditions").semantics { liveRegion = LiveRegionMode.Polite })
            }
            WebSearchPanel(it.web, LocalWebSearchHomeBindings.current) {
                val search = config.backgroundSearchTurn
                if (search != null) config.onCancelBackgroundSearch(search) else it.web.cancel()
            }
        }
        if (config.enabled && !microphoneGranted && permissionRequested) {
            Row {
                TextButton(onClick = { launcher.launch(permission) }) { Text("マイクを許可") }
                TextButton(onClick = {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                    )
                }) { Text("アプリの設定") }
            }
        }
        if (recognitionError != null && config.enabled && microphoneGranted) {
            TextButton(
                onClick = { recognitionError = null },
                modifier = Modifier.testTag("chat-live-conversation-retry"),
            ) { Text("もう一度聞く") }
        }
        lastQuestion?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("chat-live-conversation-question"),
            )
        }
        config.sesameResultContent?.invoke()
        val applianceResult = config.remoteResult
        val appliance = applianceResult?.target
        if (applianceResult != null && appliance != null) {
            Text(appliance.label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("live-remote-target"))
            Text(applianceResult.status, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.testTag("live-remote-status"))
        }
        val answerHeight = if (LocalConfiguration.current.screenHeightDp < 480) 44.dp else 112.dp
        config.answer?.takeIf(String::isNotBlank)?.let {
            Text(
                withoutWebSearchSources(it),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.heightIn(max = answerHeight)
                    .verticalScroll(rememberScrollState())
                    .testTag("chat-live-conversation-answer"),
            )
        }
        config.calendarSpeech?.onReadDetails?.let { read ->
            TextButton(onClick = read, modifier = Modifier.testTag("live-calendar-details-read")) { Text("詳細を読み上げる") }
        }
        if (appliance != null && config.onLeaveForRemote != null) {
            RemoteControlOpenButton(appliance, beforeOpen = config.onLeaveForRemote)
        }
        config.visualSearch?.takeIf { it.stage == null && it.sources.isNotEmpty() }?.let {
            LiveVisualSearchSources(it.sources)
        }
        config.memorySummary?.let {
            Text("引き継ぎ中：$it", style = MaterialTheme.typography.labelSmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("live-conversation-memory"))
            if (!config.busy && !config.speaking && config.onClearMemory != null) {
                TextButton(onClick = {
                    followUp?.close()
                    config.onClearMemory()
                }, modifier = Modifier.testTag("live-conversation-memory-clear")) {
                    Text("引き継ぎ情報を消す")
                }
            }
        }
        if (showLatency) {
            val report = config.latency?.snapshot?.collectAsState()?.value
            LiveConversationLatencyPanel(report)
        }
        if (turnComparisonEnabled && comparison != null) {
            val stats by comparison.snapshot.collectAsState()
            LiveTurnComparisonPanel(stats)
        }
        val turnMessage = config.turnError ?: if (config.readAloudUnavailable) "端末内で使える読み上げ音声がありません。" else null
        if (turnMessage != null) {
            Text(turnMessage, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
        }
    }
}
