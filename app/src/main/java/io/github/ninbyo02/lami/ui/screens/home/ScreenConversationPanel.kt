package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.asr.platform.haas.LamiHaasAsr
import io.github.ninbyo02.lami.ui.screens.settings.LiveHaasAsrPreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal tailrec fun Context.screenConversationActivity(): MainActivity? = when (this) {
    is MainActivity -> this
    is ContextWrapper -> baseContext.screenConversationActivity()
    else -> null
}

internal fun Context.supportsScreenConversation(): Boolean =
    packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

@Composable
internal fun rememberScreenConversationLauncher(
    enabled: Boolean,
    onStarted: (Long, LamiHaasAsr?) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val activity = context.screenConversationActivity()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestEnabled by rememberUpdatedState(enabled)
    val latestStarted by rememberUpdatedState(onStarted)
    val latestBorderColor by rememberUpdatedState(MaterialTheme.colorScheme.primary.toArgb())
    val recognitionOverride by rememberUpdatedState(LocalLiveSpeechRecognition.current)
    val scope = rememberCoroutineScope()
    var consent by remember { mutableStateOf<Intent?>(null) }
    var requestPending by remember { mutableStateOf(false) }
    var showAccessDialog by remember { mutableStateOf(false) }
    var textAccessRequested by remember { mutableStateOf(false) }
    var haasWarmup by remember { mutableStateOf<LamiHaasAsr?>(null) }
    fun releaseWarmup() {
        haasWarmup?.close()
        haasWarmup = null
    }
    DisposableEffect(context) { onDispose { releaseWarmup() } }
    fun notice(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    val shareLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) consent = result.data
        else {
            Log.d("LamiScreenConversation", "Screen sharing consent not granted")
            releaseWarmup()
            requestPending = false
            notice("画面共有を開始するには共有の許可が必要です。")
        }
    }
    fun requestScreen() {
        if (!latestEnabled || activity == null) {
            releaseWarmup()
            requestPending = false
            return
        }
        scope.launch {
            var warming: LamiHaasAsr? = null
            try {
                // The physical device can kill a cold GPU model process in PiP.
                // Prepare the shared HAAS service with the full activity visible,
                // before MediaProjection and the reply voice begin using resources.
                if (recognitionOverride == null && LamiHaasAsr.enabledByDefault(context) &&
                    LiveHaasAsrPreference(context).enabled.first()
                ) {
                    lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
                    if (!latestEnabled) {
                        requestPending = false
                        return@launch
                    }
                    notice("音声認識を準備しています…")
                    val engine = LamiHaasAsr(context.applicationContext)
                    warming = engine
                    try {
                        val startedAt = SystemClock.elapsedRealtime()
                        engine.prepare()
                        Log.d("LamiHaas", "screen_warmup_ready duration_ms=${SystemClock.elapsedRealtime() - startedAt}")
                        haasWarmup = engine
                        warming = null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w("LamiScreenConversation", "Unable to prepare HAAS before screen sharing", failure)
                    } catch (failure: LinkageError) {
                        Log.w("LamiScreenConversation", "Unable to initialize HAAS", failure)
                    }
                }
                if (!latestEnabled) {
                    releaseWarmup()
                    requestPending = false
                    return@launch
                }
                val manager = context.getSystemService(MediaProjectionManager::class.java)
                shareLauncher.launch(manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()))
            } catch (cancelled: CancellationException) {
                releaseWarmup()
                requestPending = false
                throw cancelled
            } catch (failure: RuntimeException) {
                releaseWarmup()
                requestPending = false
                notice("画面共有の許可画面を開けませんでした。")
            } finally {
                warming?.close()
            }
        }
    }
    val microphoneLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) requestScreen()
        else {
            requestPending = false
            notice("画面共有ライブ会話にはマイクの許可が必要です。")
        }
    }
    fun requestMicrophone() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestScreen()
        } else microphoneLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }
    val accessLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!latestEnabled || activity == null) requestPending = false
        else if (screenConversationTextAccessEnabled(context)) {
            textAccessRequested = true
            scope.launch {
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
                if (latestEnabled) requestMicrophone() else requestPending = false
            }
        } else showAccessDialog = true
    }
    if (showAccessDialog) {
        AlertDialog(
            onDismissRequest = { showAccessDialog = false; requestPending = false },
            title = { Text("画面の文字情報を利用") },
            text = {
                Text("ユーザー補助で「${context.getString(R.string.screen_conversation_access_label)}」を許可すると、画面共有ライブ会話中に表示中の文字やボタンの説明を読み取り、参照中の画面にテーマカラーの枠を表示します。")
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("screen-access-settings-open"),
                    onClick = {
                        showAccessDialog = false
                        try {
                            accessLauncher.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        } catch (failure: RuntimeException) {
                            showAccessDialog = true
                            notice("ユーザー補助の設定を開けませんでした。")
                        }
                    },
                ) { Text("許可を設定") }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.testTag("screen-access-image-only"),
                    onClick = { showAccessDialog = false; textAccessRequested = false; requestMicrophone() },
                ) { Text("画像だけで開始") }
            },
        )
    }
    LaunchedEffect(consent) {
        val granted = consent ?: return@LaunchedEffect
        // Starting the microphone foreground service requires a visible activity.
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        consent = null
        requestPending = false
        if (latestEnabled && activity != null) {
            val id = activity.startScreenConversation(granted, latestBorderColor,
                textAccessRequested && screenConversationTextAccessEnabled(context))
            if (id != null) {
                val warmup = haasWarmup
                haasWarmup = null
                try {
                    latestStarted(id, warmup)
                } catch (failure: Exception) {
                    warmup?.close()
                    ScreenConversationShare.stop(context.applicationContext, id)
                    throw failure
                }
            } else {
                releaseWarmup()
                notice("画面共有を開始できませんでした。")
            }
        } else {
            releaseWarmup()
            Log.d("LamiScreenConversation", "Conversation unavailable after screen sharing consent")
            notice("会話モデルの状態を確認して、画面共有をもう一度開始してください。")
        }
    }
    return {
        if (latestEnabled && !requestPending && activity != null) {
            requestPending = true
            textAccessRequested = screenConversationTextAccessEnabled(context)
            if (textAccessRequested) requestMicrophone()
            else showAccessDialog = true
        }
    }
}

@Composable
internal fun ScreenConversationStartItem(
    available: Boolean,
    imageSupported: Boolean,
    ready: Boolean,
    onStart: () -> Unit,
) {
    val supported = LocalContext.current.supportsScreenConversation()
    val hint = when {
        !supported -> "この端末は小窓表示に対応していません。"
        !available || !imageSupported -> "画像を認識できる会話モデルを選択してください。"
        !ready -> LIVE_CONVERSATION_DRAINING
        else -> "他のアプリの画面の変化を認識しながら音声で会話"
    }
    ListItem(
        modifier = Modifier.testTag("chat-screen-conversation-open")
            .clickable(enabled = supported && available && imageSupported && ready, onClick = onStart),
        headlineContent = { Text("画面を見ながらライブ会話") },
        supportingContent = { Text(hint) },
    )
}

/** Keep the same Compose audio controls mounted across the transition into and out of PiP. */
@Composable
internal fun ScreenConversationPanel(
    sessionId: Long,
    maxFrames: Int,
    config: ChatLiveConversationConfig,
    onDismiss: () -> Unit,
) {
    val activity = LocalContext.current.screenConversationActivity()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val share by ScreenConversationShare.state.collectAsState()
    val owned = share.sessionId == sessionId
    val compact = owned && (share.inPip || share.enteringPip)
    var enteredOnce by remember(sessionId) { mutableStateOf(false) }
    var entryFailed by remember(sessionId) { mutableStateOf(false) }
    fun enter() {
        if (activity?.enterScreenConversationPip(sessionId) == true) {
            enteredOnce = true
            entryFailed = false
        } else entryFailed = true
    }
    LaunchedEffect(sessionId, owned, share.projectionReady) {
        if (owned && share.projectionReady && !enteredOnce) {
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
            enter()
        }
    }
    BackHandler(enabled = !compact, onBack = onDismiss)
    Surface(
        modifier = Modifier.fillMaxSize().zIndex(10f).testTag("live-screen-conversation")
            .pointerInput(sessionId) { awaitPointerEventScope { while (true) awaitPointerEvent() } },
        color = MaterialTheme.colorScheme.surface,
    ) {
        Box(Modifier.fillMaxSize().padding(if (compact) 6.dp else 24.dp)) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 12.dp),
            ) {
                if (!compact) {
                    Text("画面共有ライブ会話", style = MaterialTheme.typography.titleLarge)
                    Text(
                        when {
                            entryFailed -> "小窓を開けませんでした。"
                            !owned || !share.projectionReady -> "画面共有を準備しています…"
                            else -> "画面共有は一時停止中です。小窓に戻ると会話を再開します。"
                        },
                    )
                    if (owned && share.projectionReady) Button(onClick = ::enter) { Text("小窓で会話を再開") }
                }
                ChatLiveConversationControls(
                    config = config.copy(compactScreen = true),
                    cameraReady = owned && share.frameReady,
                    framesAt = { start, end -> ScreenConversationShare.framesAt(sessionId, start, end, maxFrames) },
                )
                if (!compact) {
                    TextButton(onClick = onDismiss, modifier = Modifier.testTag("live-screen-stop")) {
                        Text("画面共有を終了")
                    }
                }
            }
        }
    }
}
