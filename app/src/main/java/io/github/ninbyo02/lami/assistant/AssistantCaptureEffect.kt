package io.github.ninbyo02.lami.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavBackStackEntry
import io.github.ninbyo02.lami.asr.recognizeWakeCommand
import io.github.ninbyo02.lami.tts.RoutedSpeechOutput
import io.github.ninbyo02.lami.tts.bluetoothSpeechMediaOutput
import io.github.ninbyo02.lami.tts.isWiredSpeechOutput
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveConversationAudioRoute
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechRecognizer
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechResult
import io.github.ninbyo02.lami.ui.screens.home.selectLiveConversationOutput
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import io.github.ninbyo02.lami.util.ChatCameraCapture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val integratedAssistantCaptureMutex = Mutex()

private const val ASSISTANT_CAPTURE_LOG_TAG = "LamiAssistantCapture"

/**
 * One explicit assistant invocation produces at most one transcript. This does not
 * start the camera conversation or a background microphone service.
 *
 * [busy] describes other app work (LLM/TTS/camera/microphone), not this request's
 * own isBusy state. The caller must show state.status and expose cancel(id) while
 * a request is pending or active, and guard the normal composer before submitting.
 */
@Composable
internal fun AssistantCaptureEffect(
    busy: Boolean,
    microphone: LiveConversationMicPreference = LiveConversationMicPreference.AUTO,
    canAttachScreenImage: Boolean = true,
    prepareCapture: suspend () -> Unit = {},
    prepareWakeReply: suspend (recognizedCommand: String?) -> FloatArray? = { null },
    onTranscript: (text: String, autoSubmit: Boolean, requestId: Long, screenImage: Uri?, screenText: String?) -> Boolean,
    onFailure: (message: String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycle = lifecycleOwner.lifecycle
    val destinationId = (lifecycleOwner as? NavBackStackEntry)?.id
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val resumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val requests by IntegratedAssistantRequests.state.collectAsState()
    // An outgoing screen must never claim or cancel the incoming screen's request.
    val request = (requests.active ?: requests.pending).takeIf { requests.captureDestinationId == destinationId }
    val requestId = request?.id
    val latestOnTranscript by rememberUpdatedState(onTranscript)
    val latestOnFailure by rememberUpdatedState(onFailure)
    val latestPrepareCapture by rememberUpdatedState(prepareCapture)
    val latestWakeReplyPreparer by rememberUpdatedState(prepareWakeReply)
    val latestImageSupported by rememberUpdatedState(canAttachScreenImage)
    var microphoneGranted by remember(context) { mutableStateOf(hasMicrophonePermission(context)) }
    var permissionRequestId by remember { mutableStateOf<Long?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val permissionOwner = permissionRequestId
        permissionRequestId = null
        microphoneGranted = granted && hasMicrophonePermission(context)
        if (!microphoneGranted && permissionOwner != null &&
            IntegratedAssistantRequests.finish(permissionOwner)
        ) {
            latestOnFailure("音声入力にはマイクの許可が必要です。アプリの権限設定から許可してください。")
        }
    }

    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                microphoneGranted = hasMicrophonePermission(context)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // Leaving this screen, including during a permission request, invalidates it.
    DisposableEffect(requestId) {
        onDispose {
            if (Log.isLoggable(ASSISTANT_CAPTURE_LOG_TAG, Log.DEBUG))
                Log.d(ASSISTANT_CAPTURE_LOG_TAG, "dispose request=$requestId destination=$destinationId")
            requestId?.let(IntegratedAssistantRequests::cancelIfInFlight)
        }
    }

    LaunchedEffect(requestId, resumed, microphoneGranted, permissionRequestId, busy, microphone) {
        if (Log.isLoggable(ASSISTANT_CAPTURE_LOG_TAG, Log.DEBUG))
            Log.d(ASSISTANT_CAPTURE_LOG_TAG, "effect request=$requestId destination=$destinationId resumed=$resumed microphone_granted=$microphoneGranted permission=$permissionRequestId busy=$busy microphone=$microphone")
        val current = request ?: return@LaunchedEffect
        if (!resumed) return@LaunchedEffect
        if (!isAssistantInputUnlocked(context)) {
            IntegratedAssistantRequests.cancel(current.id)
            return@LaunchedEffect
        }
        if (busy) {
            if (IntegratedAssistantRequests.finish(current.id)) {
                latestOnFailure("処理中のため音声入力を開始できません。完了してからもう一度呼び出してください。")
            }
            return@LaunchedEffect
        }
        if (!microphoneGranted) {
            if (permissionRequestId == null) {
                permissionRequestId = current.id
                IntegratedAssistantRequests.updateStatus(current.id, "マイクの許可を確認しています…")
                try {
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } catch (_: RuntimeException) {
                    permissionRequestId = null
                    if (IntegratedAssistantRequests.finish(current.id)) {
                        latestOnFailure("マイクの許可画面を開けませんでした。アプリの権限設定を確認してください。")
                    }
                }
            }
            return@LaunchedEffect
        }

        val owned = IntegratedAssistantRequests.claim(current.id, destinationId) ?: return@LaunchedEffect
        var screenImage: Uri? = null
        var screenText: String? = null
        try {
            latestPrepareCapture()
            if (!IntegratedAssistantRequests.isLatest(owned.id) ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
            val prepareWakeReplyForRequest = latestWakeReplyPreparer
            val latestPrepareWakeReply: suspend () -> FloatArray? = { prepareWakeReplyForRequest(owned.recognizedCommand) }
            val result = owned.recognizedCommand?.let { command ->
                if (owned.fromWakeWord) {
                    WakeWordStandby.acquireInteractiveCommunicationRoute().use {
                        replyBeforeCommand(
                            context, microphone, latestPrepareWakeReply, requireBluetoothMedia = false,
                        ) { IntegratedAssistantRequests.isLatest(owned.id) && isAssistantInputUnlocked(context) }
                    }
                }
                ChatLiveSpeechResult.Recognized(command)
            }
                ?: captureOnce(context, microphone, owned.id, owned.fromWakeWord, latestPrepareWakeReply)
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                !isAssistantInputUnlocked(context)) return@LaunchedEffect
            if (result is ChatLiveSpeechResult.Recognized &&
                isAssistantScreenQuestion(result.text, allowContextual = owned.screen != null)) {
                val now = SystemClock.elapsedRealtime()
                screenText = owned.screen?.textAt(now)
                val screenshot = owned.screen?.imageAt(now)?.takeIf {
                    screenQuestionNeedsImage(result.text, screenText) && (latestImageSupported || screenText == null)
                }
                if (screenshot == null && screenText == null) {
                    if (IntegratedAssistantRequests.finish(owned.id)) latestOnFailure(ASSISTANT_SCREEN_UNAVAILABLE)
                    return@LaunchedEffect
                }
                if (screenshot != null) {
                    IntegratedAssistantRequests.updateStatus(owned.id, "画面の画像を準備しています…")
                    try {
                        withContext(Dispatchers.IO) {
                            screenImage = ChatCameraCapture.saveAssistantScreen(context.applicationContext, screenshot)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        if (screenText == null) {
                            if (IntegratedAssistantRequests.finish(owned.id)) latestOnFailure("画面の画像を準備できませんでした。もう一度呼び出してください。")
                            return@LaunchedEffect
                        }
                    }
                }
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !isAssistantInputUnlocked(context))
                    return@LaunchedEffect
            }
            // Finishing is conditional: an old result must not clear a new request.
            if (!IntegratedAssistantRequests.finish(owned.id) ||
                !IntegratedAssistantRequests.isLatest(owned.id)
            ) return@LaunchedEffect
            when (result) {
                is ChatLiveSpeechResult.Recognized -> {
                    // A rejected or cancelled transcript must not leave an unowned screen file.
                    if (latestOnTranscript(result.text, owned.autoSubmit, owned.id, screenImage, screenText)) screenImage = null
                }
                ChatLiveSpeechResult.NoSpeech ->
                    latestOnFailure("声を聞き取れませんでした。もう一度呼び出して話しかけてください。")
                ChatLiveSpeechResult.Unavailable ->
                    latestOnFailure("端末内の日本語音声認識を利用できません。端末の音声認識設定を確認してください。")
                is ChatLiveSpeechResult.Failed -> latestOnFailure(result.message)
                null -> latestOnFailure("音声入力が時間切れになりました。もう一度呼び出してください。")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            if (IntegratedAssistantRequests.finish(owned.id)) {
                latestOnFailure("音声入力を開始または完了できませんでした。もう一度お試しください。")
            }
        } finally {
            screenImage?.let { ChatCameraCapture.delete(context.applicationContext, it) }
            // An interrupted capture invalidates its ID. Normal finish already
            // removed active ownership, so its transcript remains deliverable.
            IntegratedAssistantRequests.cancelIfInFlight(owned.id)
        }
    }
}

private fun hasMicrophonePermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private suspend fun captureOnce(
    context: Context,
    microphone: LiveConversationMicPreference,
    requestId: Long,
    fromWakeWord: Boolean = false,
    prepareWakeReply: suspend () -> FloatArray? = { null },
): ChatLiveSpeechResult? = withTimeoutOrNull(25_000L) {
    integratedAssistantCaptureMutex.withLock {
        WakeWordStandby.acquireInteractiveCommunicationRoute().use {
            val authorized = { IntegratedAssistantRequests.isLatest(requestId) && isAssistantInputUnlocked(context) }
            if (!authorized()) {
                IntegratedAssistantRequests.cancel(requestId)
                return@withTimeoutOrNull null
            }
            val mediaVolume = if (fromWakeWord) {
                context.getSystemService(AudioManager::class.java)?.let(::readWakeReplyMediaVolume)
            } else null
            val acknowledgementPlayed = fromWakeWord && replyBeforeCommand(
                context, microphone, prepareWakeReply, requireBluetoothMedia = true, authorized = authorized,
            )
            if (!authorized()) {
                IntegratedAssistantRequests.cancel(requestId)
                return@withTimeoutOrNull null
            }
            val route = ChatLiveConversationAudioRoute.open(context, microphone)
            try {
                IntegratedAssistantRequests.updateStatus(requestId, "マイクの音声経路を確認しています…")
                val routeStatus = route.status.first { it.canListen || it.error != null }
                if (!routeStatus.canListen) {
                    return@withTimeoutOrNull ChatLiveSpeechResult.Failed(
                        routeStatus.error ?: "マイクの音声経路を選択できませんでした。",
                    )
                }
                if (!authorized()) {
                    IntegratedAssistantRequests.cancel(requestId)
                    return@withTimeoutOrNull null
                }
                val onListening = { IntegratedAssistantRequests.updateStatus(requestId, "話しかけてください") }
                val onSpeechStart = { IntegratedAssistantRequests.updateStatus(requestId, "聞き取っています…") }
                val onSpeechEnd = { IntegratedAssistantRequests.updateStatus(requestId, "音声を認識しています…") }
                if (fromWakeWord) {
                    withContext(Dispatchers.IO) {
                        recognizeWakeCommand(
                            context, routeStatus.headset, onListening, onSpeechStart, onSpeechEnd,
                            prepareReply = prepareWakeReply,
                            expectedBluetoothInputType = routeStatus.bluetoothInputType,
                            mediaVolume = mediaVolume,
                            acknowledgementPlayed = acknowledgementPlayed,
                            canStartRecording = authorized,
                        )
                    }
                } else {
                    ChatLiveSpeechRecognizer.recognize(
                        context = context,
                        canStartRecording = authorized,
                        onListening = onListening,
                        onSpeechStart = onSpeechStart,
                        onSpeechEnd = onSpeechEnd,
                        onPartialTranscript = { text ->
                            IntegratedAssistantRequests.updateStatus(requestId, "聞き取り中：$text")
                        },
                    )
                }
            } finally {
                route.close()
            }
        }
    }
}

/** Play before opening SCO or when the wake detector already has the command. */
private suspend fun replyBeforeCommand(
    context: Context,
    microphone: LiveConversationMicPreference,
    prepareReply: suspend () -> FloatArray?,
    requireBluetoothMedia: Boolean,
    authorized: () -> Boolean,
): Boolean = withContext(Dispatchers.IO) {
    val audio = context.getSystemService(AudioManager::class.java) ?: return@withContext false
    val scoHeadset = runCatching {
        selectLiveConversationOutput(audio.availableCommunicationDevices, audio.communicationDevice, microphone)
            ?.takeIf { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    }.getOrNull()
    val wiredMedia = if (!requireBluetoothMedia && scoHeadset == null) {
        RoutedSpeechOutput.current(context, AudioAttributes.USAGE_MEDIA)?.device?.takeIf { isWiredSpeechOutput(it.type) }
    } else null
    val media = wiredMedia ?: bluetoothSpeechMediaOutput(audio, scoHeadset)
    if ((requireBluetoothMedia && media == null) || !authorized()) {
        return@withContext false
    }
    val reply = prepareWakeAcknowledgement(prepareReply)
    if (!authorized()) {
        reply?.fill(0f)
        return@withContext false
    }
    playWakeAcknowledgement(context, headset = false, prepared = reply, mediaOutput = media)
}
