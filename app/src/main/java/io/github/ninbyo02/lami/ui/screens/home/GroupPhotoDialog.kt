package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.tts.GroupPhotoSpeech
import io.github.ninbyo02.lami.util.ChatCameraCapture
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val GROUP_PHOTO_LOG_TAG = "GroupPhoto"
private const val GUIDE_INTERVAL_MS = 3_000L

@Composable
internal fun GroupPhotoDialog(onDismiss: () -> Unit, onAttachPhoto: ((Uri) -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val speech = remember(context) { GroupPhotoSpeech(context) }
    val speechAvailable by speech.available.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var expectedCount by rememberSaveable { mutableIntStateOf(4) }
    var running by remember { mutableStateOf(false) }
    var savedPhoto by rememberSaveable { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var listening by remember { mutableStateOf(false) }
    var pendingStart by remember { mutableStateOf(false) }

    fun start() {
        speech.stop()
        status = null
        savedPhoto = null
        running = true
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (pendingStart && granted) start()
        else if (pendingStart) status = "撮影するにはカメラへのアクセスを許可してください。"
        pendingStart = false
    }
    fun requestStart() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            start()
        } else {
            pendingStart = true
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }
    fun listenForCount() {
        if (listening) return
        listening = true
        status = "「6人で撮って」のように、撮る人数を話してください。"
        scope.launch {
            try {
                val count = (ChatLiveSpeechRecognizer.recognize(context) as? ChatLiveSpeechResult.Recognized)
                    ?.text?.let(::groupPhotoSpokenCount)
                if (count == null) {
                    status = "人数を聞き取れませんでした。もう一度話すか、人数を選んでください。"
                } else {
                    expectedCount = count
                    requestStart()
                }
            } finally {
                listening = false
            }
        }
    }
    val microphonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) listenForCount()
        else status = "音声で人数を指定するにはマイクへのアクセスを許可してください。"
    }
    DisposableEffect(lifecycle, speech) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) speech.stop()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            speech.close()
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("集合写真", style = MaterialTheme.typography.titleLarge)
                val savedUri = savedPhoto?.let(Uri::parse)
                when {
                    running -> GroupPhotoSession(
                        expectedCount = expectedCount,
                        speech = speech,
                        onStop = { message ->
                            running = false
                            status = message
                        },
                        onSaved = { uri ->
                            running = false
                            savedPhoto = uri.toString()
                        },
                    )
                    savedUri != null -> {
                        Text("写真をギャラリーに保存しました。", Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        if (onAttachPhoto != null) {
                            Button(onClick = { onAttachPhoto(savedUri) }) { Text("チャットに添付") }
                        }
                        OutlinedButton(onClick = { savedPhoto = null }) { Text("もう一枚撮る") }
                    }
                    else -> {
                        Text("撮る人数を指定してください。LAMIが声で構図を案内します。")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { expectedCount-- },
                                enabled = expectedCount > groupPhotoCountRange.first && !listening && !pendingStart,
                            ) { Text("1人減らす") }
                            OutlinedButton(
                                onClick = { expectedCount++ },
                                enabled = expectedCount < groupPhotoCountRange.last && !listening && !pendingStart,
                            ) { Text("1人増やす") }
                        }
                        Text("$expectedCount 人", style = MaterialTheme.typography.titleMedium)
                        status?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                        when (speechAvailable) {
                            null -> Text("音声案内を準備しています。")
                            false -> {
                                Text("Androidのテキスト読み上げ設定で、日本語のオフライン音声を有効にしてください。")
                                TextButton(onClick = {
                                    runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                                }) { Text("Androidのユーザー補助設定を開く") }
                            }
                            true -> {
                                Button(
                                    onClick = ::requestStart,
                                    enabled = !listening && !pendingStart,
                                    modifier = Modifier.testTag("group-photo-start"),
                                ) { Text("$expectedCount 人で撮影を始める") }
                                OutlinedButton(
                                    onClick = {
                                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                            PackageManager.PERMISSION_GRANTED
                                        ) listenForCount() else microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
                                    },
                                    enabled = !listening && !pendingStart,
                                ) { Text("声で人数を指定して始める") }
                            }
                        }
                    }
                }
                TextButton(onClick = onDismiss) { Text(if (running) "撮影を中止" else "閉じる") }
            }
        }
    }
}

@Composable
private fun GroupPhotoSession(
    expectedCount: Int,
    speech: GroupPhotoSpeech,
    onStop: (String) -> Unit,
    onSaved: (Uri) -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val session = remember { GroupPhotoSessionState(expectedCount) }
    val vision = remember(context) { GroupPhotoVision(context) }
    val main = remember(context) { ContextCompat.getMainExecutor(context) }
    DisposableEffect(session, vision, speech, view) {
        val previousKeepScreenOn = view.keepScreenOn
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = previousKeepScreenOn
            session.active = false
            session.saveJob?.cancel()
            vision.close()
            if (!session.completed) speech.stop()
        }
    }

    fun speakGuide(message: String, now: Long = SystemClock.elapsedRealtime()) {
        session.message = message
        if (now < session.nextGuideMs || speech.isSpeaking) return
        if (speech.speak(message)) session.nextGuideMs = now + GUIDE_INTERVAL_MS
    }

    fun retry(message: String) {
        session.stability.reset()
        session.latestIsCurrent = null
        session.cuePending = false
        session.capturing = false
        session.nextGuideMs = 0L
        speakGuide(message)
    }

    fun capture(camera: GroupPhotoCameraController) {
        session.capturing = true
        session.message = "撮影した写真を確認しています。"
        camera.capture { result ->
            val captureUri = result.getOrNull()
            if (!session.active || session.camera !== camera) {
                captureUri?.let { ChatCameraCapture.delete(context, it) }
                return@capture
            }
            if (captureUri == null) {
                result.exceptionOrNull()?.let { Log.w(GROUP_PHOTO_LOG_TAG, "Unable to take photo", it) }
                retry("写真を撮れませんでした。カメラを構え直してください。")
                return@capture
            }
            session.saveJob = scope.launch {
                try {
                    val photo = vision.analyzePhoto(captureUri)
                    if (!groupPhotoIsFramed(photo, expectedCount)) {
                        retry("写真で $expectedCount 人の顔を確認できませんでした。もう一度こちらを向いてください。")
                        return@launch
                    }
                    val savedUri = saveGroupPhoto(context, captureUri)
                    session.completed = true
                    speech.speak("$expectedCount 人の顔を確認しました。写真を保存しました。")
                    onSaved(savedUri)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(GROUP_PHOTO_LOG_TAG, "Unable to verify or save photo", failure)
                    onStop("写真を確認または保存できませんでした。もう一度撮影を始めてください。")
                } finally {
                    ChatCameraCapture.delete(context, captureUri)
                }
            }
        }
    }

    fun observe(frame: GroupPhotoFrame, isCurrent: () -> Boolean) {
        val camera = session.camera ?: return
        val now = SystemClock.elapsedRealtime()
        if (session.capturing || now - frame.timeMs !in 0..GROUP_PHOTO_MAX_FRAME_AGE_MS) return
        session.latestIsCurrent = isCurrent
        session.stability.observe(frame)
        if (session.cuePending || speech.isSpeaking) return
        if (session.stability.ready(now)) {
            session.cuePending = true
            session.message = GroupPhotoSpeech.SHUTTER_CUE
            val accepted = speech.speak(GroupPhotoSpeech.SHUTTER_CUE) { played ->
                session.cuePending = false
                if (!session.active || session.camera !== camera) return@speak
                if (!played) {
                    onStop("撮影の掛け声を再生できませんでした。日本語の読み上げ音声を確認してください。")
                } else if (session.latestIsCurrent?.invoke() == true &&
                    session.stability.readyAfterCue(SystemClock.elapsedRealtime(), cueStartedMs = now)
                ) {
                    capture(camera)
                } else {
                    retry("構図が変わりました。みなさん、もう一度カメラを向いてください。")
                }
            }
            if (!accepted) {
                session.cuePending = false
                onStop("撮影の掛け声を再生できませんでした。日本語の読み上げ音声を確認してください。")
            }
            return
        }

        val adjustment = groupPhotoAdjustment(frame, expectedCount)
        if (frame.faces.size in 1 until expectedCount) {
            if (session.shortfallSinceMs == null) session.shortfallSinceMs = now
        } else {
            session.shortfallSinceMs = null
        }
        val needsRoom = adjustment == GroupPhotoAdjustment.MORE_ROOM ||
            (adjustment != null && adjustment != GroupPhotoAdjustment.CLOSER && frame.faces.size < expectedCount) ||
            session.shortfallSinceMs?.let { now - it >= 1_500L } == true
        if (needsRoom && camera.canWiden && camera.widen()) {
            session.stability.reset()
            session.latestIsCurrent = null
            session.message = "画角を広げています。"
            return
        }
        when {
            adjustment == GroupPhotoAdjustment.LEFT && camera.isFrontFacing ->
                speakGuide(GroupPhotoAdjustment.RIGHT.message, now)
            adjustment == GroupPhotoAdjustment.RIGHT && camera.isFrontFacing ->
                speakGuide(GroupPhotoAdjustment.LEFT.message, now)
            adjustment != null -> speakGuide(adjustment.message, now)
            frame.faces.isEmpty() -> speakGuide("顔が見えていません。みなさん、カメラを向いてください。", now)
            frame.faces.size != expectedCount -> speakGuide("今は ${frame.faces.size} 人の顔が見えます。", now)
            groupPhotoHasExtraPerson(frame, expectedCount) ->
                speakGuide("ほかの人も写っているようです。撮る人たちにカメラを向け直してください。", now)
            else -> session.message = "$expectedCount 人の顔が見えます。そのままお待ちください。"
        }
    }

    Box(Modifier.fillMaxWidth().aspectRatio(4f / 3f)) {
        GroupPhotoCamera(
            modifier = Modifier.matchParentSize(),
            analyzer = { image, isCurrent ->
                vision.analyze(image) { result ->
                    main.execute {
                        if (!session.active || !isCurrent()) return@execute
                        result.fold(
                            onSuccess = { observe(it, isCurrent) },
                            onFailure = {
                                Log.w(GROUP_PHOTO_LOG_TAG, "Unable to detect people", it)
                                onStop("人物検出を開始できませんでした。")
                            },
                        )
                    }
                }
            },
            onReady = { camera ->
                if (session.active && !session.completed && session.camera !== camera) {
                    session.camera = camera
                    session.stability.reset()
                    session.latestIsCurrent = null
                    session.cuePending = false
                    session.capturing = false
                    session.saveJob?.cancel()
                    session.saveJob = null
                    session.nextGuideMs = 0L
                    session.shortfallSinceMs = null
                    session.message = "カメラを準備しています。"
                    speech.stop()
                }
            },
            onError = { message -> if (session.active) onStop(message) },
        )
    }
    Text("撮影する人数  $expectedCount 人")
    Text(session.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

private class GroupPhotoSessionState(expectedCount: Int) {
    var active = true
    var completed = false
    var cuePending = false
    var capturing = false
    var camera: GroupPhotoCameraController? = null
    var latestIsCurrent: (() -> Boolean)? = null
    var saveJob: Job? = null
    var nextGuideMs = 0L
    var shortfallSinceMs: Long? = null
    var message by mutableStateOf("カメラを準備しています。")
    val stability = GroupPhotoStability(expectedCount)
}

private suspend fun saveGroupPhoto(context: Context, capture: Uri): Uri {
    val resolver = context.contentResolver
    var pendingUri: Uri? = null
    return try {
        withContext(Dispatchers.IO) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "LAMI_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LAMI")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val destination = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Unable to create a gallery photo")
            pendingUri = destination
            val input = resolver.openInputStream(capture) ?: throw IOException("Unable to read the captured photo")
            input.use { source ->
                val output = resolver.openOutputStream(destination) ?: throw IOException("Unable to write the gallery photo")
                output.use { source.copyTo(it) }
            }
            ensureActive()
            val published = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            if (resolver.update(destination, published, null, null) != 1) {
                throw IOException("Unable to publish the gallery photo")
            }
            destination
        }
    } catch (failure: Exception) {
        pendingUri?.let { destination ->
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { resolver.delete(destination, null, null) }
            }
        }
        throw failure
    }
}
