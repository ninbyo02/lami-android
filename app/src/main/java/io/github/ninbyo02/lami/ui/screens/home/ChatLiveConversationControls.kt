package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import kotlinx.coroutines.delay

internal data class ChatLiveConversationConfig(
    val enabled: Boolean,
    val busy: Boolean,
    val microphone: LiveConversationMicPreference,
    val onQuestion: (List<ChatLiveCameraFrame>, String, Long?) -> Boolean,
    val answer: String? = null,
    val speaking: Boolean = false,
    val turnError: String? = null,
    val readAloudUnavailable: Boolean = false,
)

@Composable
internal fun ChatLiveConversationControls(
    config: ChatLiveConversationConfig,
    cameraReady: Boolean,
    framesAt: (Long, Long) -> List<ChatLiveCameraFrame>,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val resumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val latestConfig by rememberUpdatedState(config)
    val latestFramesAt by rememberUpdatedState(framesAt)
    val permission = Manifest.permission.RECORD_AUDIO
    fun hasPermission() = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    var microphoneGranted by remember(context) { mutableStateOf(hasPermission()) }
    var permissionRequested by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        microphoneGranted = it
    }
    LaunchedEffect(resumed, config.enabled, microphoneGranted) {
        if (resumed && config.enabled && !microphoneGranted && !permissionRequested) {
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
    DisposableEffect(context, config.microphone, audioActive) {
        if (audioActive) {
            val route = ChatLiveConversationAudioRoute.open(context, config.microphone)
            audioRoute = route
            onDispose {
                audioRoute = null
                route.close()
            }
        } else {
            onDispose {}
        }
    }
    val routeStatus = audioRoute?.status?.collectAsState()?.value
    var recognitionStatus by remember { mutableStateOf("発話を待っています") }
    var recognitionError by remember { mutableStateOf<String?>(null) }
    var lastQuestion by remember { mutableStateOf<String?>(null) }
    var awaitingTurn by remember { mutableStateOf(false) }
    LaunchedEffect(awaitingTurn, config.busy) {
        if (awaitingTurn) {
            if (!config.busy) {
                delay(3_000)
                recognitionError = "質問を開始できませんでした。"
            }
            awaitingTurn = false
        }
    }

    val mayListen = audioActive && cameraReady && routeStatus?.canListen == true &&
        !config.busy && !awaitingTurn && recognitionError == null
    LaunchedEffect(mayListen, audioRoute, routeStatus?.label) {
        if (!mayListen) return@LaunchedEffect
        while (true) {
            recognitionStatus = "発話を待っています"
            var speechStartedAt = SystemClock.elapsedRealtime()
            var speechEndedAt: Long? = null
            var speechFrames: List<ChatLiveCameraFrame>? = null
            val result = ChatLiveSpeechRecognizer.recognize(
                context = context,
                onListening = { recognitionStatus = "発話を待っています" },
                onSpeechStart = {
                    speechStartedAt = SystemClock.elapsedRealtime()
                    recognitionStatus = "聞き取り中…"
                },
                onSpeechEnd = {
                    val endedAt = SystemClock.elapsedRealtime()
                    speechEndedAt = endedAt
                    speechFrames = latestFramesAt(speechStartedAt, endedAt)
                    recognitionStatus = "文字起こし中…"
                },
            )
            when (result) {
                is ChatLiveSpeechResult.Recognized -> {
                    val frames = speechFrames ?: latestFramesAt(speechStartedAt, SystemClock.elapsedRealtime())
                    if (frames.isEmpty()) {
                        recognitionStatus = "映像を取得できませんでした。もう一度話してください。"
                        delay(600)
                    } else {
                        if (latestConfig.enabled && !latestConfig.busy &&
                            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            latestConfig.onQuestion(frames, result.text, speechEndedAt)
                        ) {
                            lastQuestion = result.text
                            awaitingTurn = true
                        } else {
                            recognitionError = "質問を開始できませんでした。"
                        }
                        return@LaunchedEffect
                    }
                }
                ChatLiveSpeechResult.NoSpeech -> delay(400)
                ChatLiveSpeechResult.Unavailable -> {
                    recognitionError = "端末内の日本語音声認識を利用できません。端末の音声認識設定を確認してください。"
                    return@LaunchedEffect
                }
                is ChatLiveSpeechResult.Failed -> {
                    recognitionError = result.message
                    return@LaunchedEffect
                }
            }
        }
    }

    val status = when {
        !config.enabled -> "画像入力に対応したローカルモデルを選択してください。"
        !microphoneGranted -> "ライブ会話にはマイクの許可が必要です。"
        config.speaking -> "読み上げ中…"
        config.busy || awaitingTurn -> "回答中…"
        recognitionError != null -> recognitionError
        !cameraReady -> "映像を準備中…"
        routeStatus?.canListen != true -> routeStatus?.error ?: "マイクを準備中…"
        else -> recognitionStatus
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (routeStatus != null) {
            Text(
                "音声経路　${routeStatus.label}",
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("chat-live-conversation-microphone"),
            )
        }
        status?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("chat-live-conversation-status")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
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
        if (recognitionError != null && config.enabled && microphoneGranted && !config.busy) {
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
        val answerHeight = if (LocalConfiguration.current.screenHeightDp < 480) 44.dp else 112.dp
        config.answer?.takeIf(String::isNotBlank)?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.heightIn(max = answerHeight)
                    .verticalScroll(rememberScrollState())
                    .testTag("chat-live-conversation-answer"),
            )
        }
        val turnMessage = config.turnError ?: if (config.readAloudUnavailable) "端末内で使える読み上げ音声がありません。" else null
        if (turnMessage != null) {
            Text(turnMessage, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
        }
    }
}
