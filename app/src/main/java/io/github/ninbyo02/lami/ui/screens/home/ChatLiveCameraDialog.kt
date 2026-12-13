package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.Surface.ROTATION_0
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.util.ChatLiveVoiceRecorder
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val CAMERA_LOG_TAG = "ChatLiveCamera"
private const val MAX_FRAME_EDGE_PX = 960
private const val FRAME_JPEG_QUALITY = 85
private const val MIN_SAMPLE_ATTEMPT_INTERVAL_MS = 1_000L

@Composable
internal fun ChatLiveCameraDialog(
    onDismiss: () -> Unit,
    onFramesSelected: (List<ChatLiveCameraFrame>) -> Unit,
    maxFrames: Int,
    onVoiceQuestion: ((List<ChatLiveCameraFrame>, ByteArray) -> Unit)? = null,
    conversation: ChatLiveConversationConfig? = null,
    previewContent: (@Composable () -> Unit)? = null,
    recognition: ChatLiveSpeechRecognition? = null,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val cameraPermission = Manifest.permission.CAMERA
    fun hasPermission() = ContextCompat.checkSelfPermission(context, cameraPermission) ==
        PackageManager.PERMISSION_GRANTED

    var permissionGranted by remember(context) { mutableStateOf(hasPermission()) }
    var permissionRequested by rememberSaveable { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionGranted = granted
        if (!granted) conversation?.camera?.let { it.fail("カメラの権限がありません。音声のみで続けられます。", it.epoch) }
    }
    val cameraEnabled = conversation?.camera?.enabled ?: true
    LaunchedEffect(cameraEnabled, conversation?.camera?.epoch) {
        if (!cameraEnabled) permissionRequested = false
        if (cameraEnabled && !permissionGranted) {
            permissionRequested = true
            permissionLauncher.launch(cameraPermission)
        }
    }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) permissionGranted = hasPermission()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LiveConversationDialogFrame(isLiveConversation = conversation != null, onDismiss = onDismiss) {
        conversation?.takeIf { it.camera != null }?.let { config ->
            val camera = checkNotNull(config.camera)
            ChatLiveConversationControls(config, camera.ready,
                framesAt = { start, end -> camera.frames(start, end).takeLast(maxFrames) }, recognition = recognition)
            LiveConversationCameraControls(config)
        }
        if (!cameraEnabled) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("音声だけで会話しています。", style = MaterialTheme.typography.bodyMedium)
            }
        } else if (permissionGranted) {
            if (previewContent != null && conversation != null) {
                previewContent()
            } else {
                ChatLiveCameraPreview(
                    maxFrames = maxFrames,
                    onFramesSelected = onFramesSelected,
                    onVoiceQuestion = onVoiceQuestion,
                    conversation = conversation,
                    showConversationControls = conversation?.camera == null,
                    cameraController = conversation?.camera,
                )
            }
        } else {
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
            ) {
                Text("ライブカメラを使うにはカメラの権限が必要です。", textAlign = TextAlign.Center)
                Button(onClick = {
                    permissionRequested = true
                    permissionLauncher.launch(cameraPermission)
                }) {
                    Text("権限を許可")
                }
                if (permissionRequested) {
                    TextButton(onClick = {
                        val settings = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null),
                        )
                        context.startActivity(settings)
                    }) {
                        Text("アプリの設定を開く")
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.ChatLiveCameraPreview(
    maxFrames: Int,
    onFramesSelected: (List<ChatLiveCameraFrame>) -> Unit,
    onVoiceQuestion: ((List<ChatLiveCameraFrame>, ByteArray) -> Unit)?,
    conversation: ChatLiveConversationConfig?,
    showConversationControls: Boolean = true,
    cameraController: LiveConversationCamera? = null,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val buffer = remember(cameraController) { cameraController?.buffer ?: ChatLiveCameraBuffer() }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var frameCount by remember { mutableIntStateOf(0) }
    var cameraFailure by remember { mutableStateOf<String?>(null) }
    var sampleFailed by remember { mutableStateOf(false) }
    var selectionSubmitted by remember { mutableStateOf(false) }
    var voiceBusy by remember { mutableStateOf(false) }
    var voiceStatus by remember { mutableStateOf<String?>(null) }

    fun framesForUtterance(startedAt: Long, endedAt: Long): List<ChatLiveCameraFrame> {
        val recent = buffer.snapshot(endedAt, maxFrames)
        return recent.filter { it.elapsedRealtimeMs >= startedAt }.ifEmpty { recent.takeLast(1) }
    }

    fun selectFrames(limit: Int, minimum: Int = 1) {
        if (selectionSubmitted || voiceBusy) return
        val snapshot = buffer.snapshot(SystemClock.elapsedRealtime())
        frameCount = snapshot.size
        val frames = snapshot.takeLast(minOf(limit, maxFrames).coerceAtLeast(0))
        if (frames.size >= minimum) {
            selectionSubmitted = true
            onFramesSelected(frames)
        }
    }

    if (conversation != null) {
        if (showConversationControls) ChatLiveConversationControls(
            config = conversation,
            cameraReady = cameraFailure == null && maxFrames > 0 && frameCount > 0,
            framesAt = { start, end -> framesForUtterance(start, end) },
        )
    } else {
        if (onVoiceQuestion != null) {
            LiveCameraVoiceQuestionButton(
                enabled = cameraFailure == null && !selectionSubmitted && maxFrames > 0 && frameCount > 0,
                framesAt = { start, end -> framesForUtterance(start, end) },
                onBusyChanged = { voiceBusy = it },
                onStatusChanged = { voiceStatus = it },
                onQuestionReady = { frames, wav ->
                    if (!selectionSubmitted) {
                        selectionSubmitted = true
                        onVoiceQuestion(frames, wav)
                    }
                },
            )
        }
        Button(
            onClick = { selectFrames(1) },
            enabled = cameraFailure == null && !selectionSubmitted && !voiceBusy && maxFrames > 0 && frameCount > 0,
            modifier = Modifier.fillMaxWidth().testTag("chat-live-camera-latest"),
        ) {
            Text("最新1枚を添付")
        }
        if (maxFrames > 1) {
            OutlinedButton(
                onClick = { selectFrames(maxFrames, minimum = 2) },
                enabled = cameraFailure == null && !selectionSubmitted && !voiceBusy && frameCount > 1,
                modifier = Modifier.fillMaxWidth().testTag("chat-live-camera-recent"),
            ) {
                Text("直近の画像を添付")
            }
        }
    }

    Box(
        modifier = Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            factory = { viewContext ->
                PreviewView(viewContext).apply {
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = PreviewView.ScaleType.FIT_CENTER
                    previewView = this
                }
            },
            modifier = Modifier.fillMaxSize().testTag("chat-live-camera-preview"),
        )
        val status = cameraFailure ?: voiceStatus ?: when {
            sampleFailed -> "映像を読み取れませんでした。"
            frameCount == 0 -> "カメラを起動中…"
            else -> null
        }
        if (status != null) {
            Text(
                status,
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.background(Color.Black.copy(alpha = 0.72f)).padding(12.dp),
            )
        }
    }

    previewView?.let { view ->
        DisposableEffect(view, lifecycleOwner, cameraController?.epoch) {
            val cameraEpoch = cameraController?.epoch
            val mainExecutor = ContextCompat.getMainExecutor(context)
            val analyzerExecutor = Executors.newSingleThreadExecutor()
            val lifecycle = lifecycleOwner.lifecycle
            val isStarted = AtomicBoolean(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            val captureGeneration = AtomicInteger()
            val samplePending = AtomicBoolean()
            var disposed = false
            var nextSampleAttemptMs = 0L
            var cameraProvider: ProcessCameraProvider? = null
            var cameraState: LiveData<CameraState>? = null
            val preview = Preview.Builder().build()
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(
                    ResolutionSelector.Builder().setResolutionStrategy(
                        ResolutionStrategy(Size(960, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                    ).build(),
                )
                .setTargetRotation(view.display?.rotation ?: ROTATION_0)
                .build()
            val stateObserver = Observer<CameraState> { state ->
                cameraFailure = state.error?.let { error ->
                    if (error.type == CameraState.ErrorType.CRITICAL) {
                        "カメラを利用できませんでした。"
                    } else {
                        "カメラが空くのを待っています。"
                    }
                }
                if (cameraEpoch != null) cameraController?.fail(cameraFailure, cameraEpoch)
            }
            val lifecycleObserver = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> isStarted.set(true)
                    Lifecycle.Event.ON_STOP -> {
                        isStarted.set(false)
                        captureGeneration.incrementAndGet()
                        if (cameraEpoch != null) cameraController?.clearFrames(cameraEpoch) else buffer.clear()
                        frameCount = 0
                        sampleFailed = false
                    }
                    else -> Unit
                }
            }
            lifecycle.addObserver(lifecycleObserver)
            val displayManager = context.getSystemService(DisplayManager::class.java)
            val displayListener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) = Unit
                override fun onDisplayChanged(displayId: Int) {
                    val display = view.display ?: return
                    if (display.displayId == displayId) analysis.targetRotation = display.rotation
                }
            }
            displayManager?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
            analysis.setAnalyzer(analyzerExecutor) { image ->
                try {
                    val now = SystemClock.elapsedRealtime()
                    val generation = captureGeneration.get()
                    if (!isStarted.get() || now < nextSampleAttemptMs || !buffer.shouldSample(now)) return@setAnalyzer
                    if (!samplePending.compareAndSet(false, true)) return@setAnalyzer
                    nextSampleAttemptMs = now + MIN_SAMPLE_ATTEMPT_INTERVAL_MS
                    val frame = try {
                        ChatLiveCameraFrame(image.toLiveCameraJpeg(), now)
                    } catch (failure: RuntimeException) {
                        Log.w(CAMERA_LOG_TAG, "Unable to encode a camera frame", failure)
                        null
                    }
                    mainExecutor.execute {
                        samplePending.set(false)
                        if (!disposed && isStarted.get() && captureGeneration.get() == generation &&
                            (cameraController == null || cameraController.enabled && cameraController.epoch == cameraEpoch)) {
                            sampleFailed = frame == null
                            if (frame == null && cameraEpoch != null)
                                cameraController?.fail("映像を読み取れませんでした。音声のみで続けられます。", cameraEpoch)
                            if (frame != null) {
                                if (cameraEpoch != null) cameraController?.offer(frame, cameraEpoch) else buffer.offer(frame)
                            }
                            frameCount = buffer.snapshot(SystemClock.elapsedRealtime()).size
                        }
                    }
                } finally {
                    image.close()
                }
            }
            try {
                val providerFuture = ProcessCameraProvider.getInstance(context.applicationContext)
                providerFuture.addListener({
                    if (!disposed) {
                        try {
                            val provider = providerFuture.get()
                            cameraProvider = provider
                            val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                                CameraSelector.DEFAULT_BACK_CAMERA
                            } else {
                                CameraSelector.DEFAULT_FRONT_CAMERA
                            }
                            preview.setSurfaceProvider(view.surfaceProvider)
                            analysis.targetRotation = view.display?.rotation ?: ROTATION_0
                            val camera = provider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                            cameraState = camera.cameraInfo.cameraState.also { it.observe(lifecycleOwner, stateObserver) }
                        } catch (failure: Exception) {
                            Log.w(CAMERA_LOG_TAG, "Unable to bind the live camera", failure)
                            cameraFailure = "カメラを起動できませんでした。"
                            if (cameraEpoch != null) cameraController?.fail(cameraFailure, cameraEpoch)
                        }
                    }
                }, mainExecutor)
            } catch (failure: IllegalStateException) {
                Log.w(CAMERA_LOG_TAG, "Unable to initialize CameraX", failure)
                cameraFailure = "カメラを起動できませんでした。"
                if (cameraEpoch != null) cameraController?.fail(cameraFailure, cameraEpoch)
            }
            onDispose {
                disposed = true
                isStarted.set(false)
                lifecycle.removeObserver(lifecycleObserver)
                displayManager?.unregisterDisplayListener(displayListener)
                cameraState?.removeObserver(stateObserver)
                analysis.clearAnalyzer()
                cameraProvider?.unbind(preview, analysis)
                analyzerExecutor.shutdown()
                if (cameraEpoch != null) cameraController?.clearFrames(cameraEpoch) else buffer.clear()
            }
        }
    }
}

private enum class VoiceCaptureStage { Starting, Recording, LimitReached, Finishing }

private class LiveCameraVoiceCapture(val startedByTouch: Boolean) {
    val release = CompletableDeferred<Boolean>()
    var startedAtMs = SystemClock.elapsedRealtime()
    var frames: List<ChatLiveCameraFrame>? = null
    var stage by mutableStateOf(VoiceCaptureStage.Starting)
    var job: Job? = null
}

@Composable
private fun LiveCameraVoiceQuestionButton(
    enabled: Boolean,
    framesAt: (startedAt: Long, endedAt: Long) -> List<ChatLiveCameraFrame>,
    onBusyChanged: (Boolean) -> Unit,
    onStatusChanged: (String?) -> Unit,
    onQuestionReady: (List<ChatLiveCameraFrame>, ByteArray) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val currentFramesAt by rememberUpdatedState(framesAt)
    val currentOnBusyChanged by rememberUpdatedState(onBusyChanged)
    val currentOnStatusChanged by rememberUpdatedState(onStatusChanged)
    val currentOnQuestionReady by rememberUpdatedState(onQuestionReady)
    var active by remember { mutableStateOf<LiveCameraVoiceCapture?>(null) }
    val permission = Manifest.permission.RECORD_AUDIO
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        currentOnStatusChanged(
            if (granted) "マイクを許可しました。押して話してください。"
            else "音声で質問するにはマイクへのアクセスを許可してください。",
        )
    }

    fun cancelCapture() {
        val capture = active ?: return
        capture.release.complete(false)
        capture.job?.cancel()
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) cancelCapture()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            cancelCapture()
            currentOnBusyChanged(false)
            currentOnStatusChanged(null)
        }
    }
    LaunchedEffect(enabled) {
        if (!enabled) cancelCapture()
    }

    fun begin(startedByTouch: Boolean): LiveCameraVoiceCapture? {
        if (!enabled || active != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return null
        if (ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(permission)
            return null
        }
        val capture = LiveCameraVoiceCapture(startedByTouch)
        active = capture
        currentOnBusyChanged(true)
        currentOnStatusChanged(null)
        capture.job = scope.launch {
            try {
                val wav = ChatLiveVoiceRecorder.recordUntil(
                    release = capture.release,
                    onRecordingStarted = {
                        val now = SystemClock.elapsedRealtime()
                        withContext(Dispatchers.Main.immediate) {
                            capture.startedAtMs = now
                            if (!capture.release.isCompleted) capture.stage = VoiceCaptureStage.Recording
                        }
                    },
                    onLimitReached = {
                        val now = SystemClock.elapsedRealtime()
                        withContext(Dispatchers.Main.immediate) {
                            if (!capture.release.isCompleted) {
                                capture.frames = currentFramesAt(capture.startedAtMs, now)
                                capture.stage = VoiceCaptureStage.LimitReached
                            }
                        }
                    },
                )
                if (active !== capture || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
                val frames = capture.frames ?: return@launch
                when {
                    wav == null -> currentOnStatusChanged("音声を取り込めませんでした。ボタンを押したまま話してください。")
                    frames.isEmpty() -> currentOnStatusChanged("カメラの画像を取り込めませんでした。")
                    else -> currentOnQuestionReady(frames, wav)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(CAMERA_LOG_TAG, "Unable to record a live camera question", failure)
                currentOnStatusChanged("マイクで録音できませんでした。")
            } finally {
                if (active === capture) {
                    active = null
                    currentOnBusyChanged(false)
                }
            }
        }
        return capture
    }

    fun finish(capture: LiveCameraVoiceCapture?, send: Boolean) {
        if (capture == null || active !== capture || capture.release.isCompleted) return
        if (!send || !enabled || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            cancelCapture()
            return
        }
        if (capture.frames == null) {
            capture.frames = currentFramesAt(capture.startedAtMs, SystemClock.elapsedRealtime())
        }
        capture.stage = VoiceCaptureStage.Finishing
        capture.release.complete(true)
    }

    fun toggle(): Boolean {
        val capture = active
        if (capture == null) {
            begin(startedByTouch = false)
        } else if (!capture.startedByTouch) {
            finish(capture, send = true)
        }
        return true
    }

    val touchStart by rememberUpdatedState<(Boolean) -> LiveCameraVoiceCapture?> { startedByTouch ->
        begin(startedByTouch)
    }
    val touchFinish by rememberUpdatedState<(LiveCameraVoiceCapture?, Boolean) -> Unit> { capture, send ->
        finish(capture, send)
    }
    val capture = active
    val interactive = enabled && capture?.stage != VoiceCaptureStage.Finishing
    val label = when (capture?.stage) {
        null -> "押して話す"
        VoiceCaptureStage.Starting -> "マイクを起動中…"
        VoiceCaptureStage.Recording -> if (capture.startedByTouch) "録音中・離して送信" else "録音中・タップして送信"
        VoiceCaptureStage.LimitReached -> if (capture.startedByTouch) "録音完了・離して送信" else "録音完了・タップして送信"
        VoiceCaptureStage.Finishing -> "送信準備中…"
    }
    val background = when {
        !interactive -> MaterialTheme.colorScheme.surfaceVariant
        capture != null -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    val foreground = when {
        !interactive -> MaterialTheme.colorScheme.onSurfaceVariant
        capture != null -> MaterialTheme.colorScheme.onTertiary
        else -> MaterialTheme.colorScheme.onPrimary
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(MaterialTheme.shapes.extraLarge)
            .background(background)
            .testTag("chat-live-camera-voice")
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (!interactive) disabled()
                else onClick(if (capture == null) "録音を開始" else "録音を送信") { toggle() }
            }
            .onKeyEvent { event ->
                if (!interactive) return@onKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                        if (event.type == KeyEventType.KeyUp) toggle()
                        true
                    }
                    else -> false
                }
            }
            .focusable(enabled = interactive)
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    val pressedCapture = touchStart(true)
                    try {
                        val released = tryAwaitRelease()
                        touchFinish(pressedCapture, released)
                    } finally {
                        touchFinish(pressedCapture, false)
                    }
                })
            },
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            color = foreground,
            style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.Center,
        )
    }
}

private fun ImageProxy.toLiveCameraJpeg(): ByteArray {
    val source = toBitmap()
    try {
        val crop = cropRect
        val scale = minOf(1f, MAX_FRAME_EDGE_PX.toFloat() / maxOf(crop.width(), crop.height()))
        val transform = Matrix().apply {
            postRotate(imageInfo.rotationDegrees.toFloat())
            postScale(scale, scale)
        }
        val frame = Bitmap.createBitmap(source, crop.left, crop.top, crop.width(), crop.height(), transform, true)
        try {
            return ByteArrayOutputStream().use { output ->
                check(frame.compress(Bitmap.CompressFormat.JPEG, FRAME_JPEG_QUALITY, output))
                output.toByteArray()
            }
        } finally {
            if (frame !== source) frame.recycle()
        }
    } finally {
        source.recycle()
    }
}
