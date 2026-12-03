package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.util.Size
import android.view.Surface
import androidx.annotation.MainThread
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.util.ChatCameraCapture
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val GROUP_PHOTO_CAMERA_TAG = "GroupPhotoCamera"
private const val GROUP_PHOTO_ANALYSIS_INTERVAL_MS = 160L
private const val GROUP_PHOTO_ZOOM_SETTLE_MS = 300L

@Composable
internal fun GroupPhotoCamera(
    modifier: Modifier = Modifier,
    analyzer: (image: ImageProxy, isCurrent: () -> Boolean) -> Unit,
    onReady: (GroupPhotoCameraController?) -> Unit,
    onError: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentAnalyzer by rememberUpdatedState(analyzer)
    val currentOnReady by rememberUpdatedState(onReady)
    val currentOnError by rememberUpdatedState(onError)
    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var previewSize by remember { mutableStateOf(IntSize.Zero) }
    var rotation by remember { mutableStateOf(Surface.ROTATION_0) }

    AndroidView(
        factory = { viewContext ->
            PreviewView(viewContext).apply {
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                scaleType = PreviewView.ScaleType.FILL_CENTER
                previewView = this
            }
        },
        modifier = modifier.onSizeChanged { previewSize = it },
    )

    val view = previewView ?: return
    DisposableEffect(view) {
        val displayManager = context.getSystemService(DisplayManager::class.java)
        rotation = view.display?.rotation ?: Surface.ROTATION_0
        val displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                val display = view.display ?: return
                if (display.displayId == displayId) rotation = display.rotation
            }
        }
        displayManager?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        onDispose { displayManager?.unregisterDisplayListener(displayListener) }
    }

    if (previewSize.width <= 0 || previewSize.height <= 0) return
    DisposableEffect(view, lifecycleOwner, previewSize, rotation) {
        val appContext = context.applicationContext
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val lifecycle = lifecycleOwner.lifecycle
        val frames = GroupPhotoCameraFrames()
        var provider: ProcessCameraProvider? = null
        var cameraState: LiveData<CameraState>? = null
        var controller: GroupPhotoCameraController? = null
        var open = false
        var publishedReady = false
        var disposed = false

        val preview = Preview.Builder().setTargetRotation(rotation).build()
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(
                ResolutionSelector.Builder().setResolutionStrategy(
                    ResolutionStrategy(Size(960, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                ).build(),
            )
            .setTargetRotation(rotation)
            .build()
        val still = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setTargetRotation(rotation)
            .build()
        val viewPort = ViewPort.Builder(Rational(previewSize.width, previewSize.height), rotation)
            .setScaleType(ViewPort.FILL_CENTER)
            .build()

        fun publishAvailability() {
            val ready = !disposed && open && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (ready == publishedReady) return
            publishedReady = ready
            frames.setActive(ready)
            currentOnReady(controller.takeIf { ready })
            if (!ready) controller?.discardPendingCapture()
        }

        val lifecycleObserver = LifecycleEventObserver { _, _ -> publishAvailability() }
        val stateObserver = Observer<CameraState> { state ->
            open = state.type == CameraState.Type.OPEN && state.error == null
            publishAvailability()
            if (state.error?.type == CameraState.ErrorType.CRITICAL) {
                currentOnError("カメラを利用できませんでした。")
            }
        }
        lifecycle.addObserver(lifecycleObserver)

        var nextAnalysisTime = 0L
        analysis.setAnalyzer(analysisExecutor) { image ->
            val now = SystemClock.elapsedRealtime()
            val generation = frames.generation()
            if (now < nextAnalysisTime || !frames.canAnalyze(now)) {
                image.close()
                return@setAnalyzer
            }
            nextAnalysisTime = now + GROUP_PHOTO_ANALYSIS_INTERVAL_MS
            try {
                currentAnalyzer(image) {
                    val currentTime = SystemClock.elapsedRealtime()
                    currentTime - now <= GROUP_PHOTO_MAX_FRAME_AGE_MS &&
                        frames.canAnalyze(currentTime) && frames.generation() == generation
                }
            } catch (failure: Exception) {
                image.close()
                Log.w(GROUP_PHOTO_CAMERA_TAG, "Unable to pass a group photo frame to analysis", failure)
            }
        }

        try {
            val providerFuture = ProcessCameraProvider.getInstance(appContext)
            providerFuture.addListener({
                if (!disposed) {
                    try {
                        val cameraProvider = providerFuture.get()
                        provider = cameraProvider
                        val rear = cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
                        val selector = if (rear) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                        preview.setSurfaceProvider(view.surfaceProvider)
                        val useCases = UseCaseGroup.Builder()
                            .setViewPort(viewPort)
                            .addUseCase(preview)
                            .addUseCase(analysis)
                            .addUseCase(still)
                            .build()
                        val camera = cameraProvider.bindToLifecycle(lifecycleOwner, selector, useCases)
                        controller = GroupPhotoCameraController(appContext, camera, still, frames, isFrontFacing = !rear)
                        cameraState = camera.cameraInfo.cameraState.also { it.observe(lifecycleOwner, stateObserver) }
                    } catch (failure: Exception) {
                        Log.w(GROUP_PHOTO_CAMERA_TAG, "Unable to bind the group photo camera", failure)
                        currentOnError("カメラを起動できませんでした。")
                    }
                }
            }, mainExecutor)
        } catch (failure: IllegalStateException) {
            Log.w(GROUP_PHOTO_CAMERA_TAG, "Unable to initialize CameraX", failure)
            currentOnError("カメラを起動できませんでした。")
        }
        onDispose {
            disposed = true
            publishAvailability()
            lifecycle.removeObserver(lifecycleObserver)
            cameraState?.removeObserver(stateObserver)
            analysis.clearAnalyzer()
            provider?.unbind(preview, analysis, still)
            analysisExecutor.shutdown()
        }
    }
}

internal class GroupPhotoCameraFrames {
    private val active = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private val readyAt = AtomicLong(0L)

    fun generation(): Int = generation.get()

    fun canAnalyze(now: Long): Boolean = active.get() && now >= readyAt.get()

    fun setActive(value: Boolean) {
        active.set(value)
        generation.incrementAndGet()
    }

    fun startZoom() {
        readyAt.set(Long.MAX_VALUE)
        generation.incrementAndGet()
    }

    fun finishZoom() {
        readyAt.set(SystemClock.elapsedRealtime() + GROUP_PHOTO_ZOOM_SETTLE_MS)
    }
}

@MainThread
internal class GroupPhotoCameraController(
    private val context: Context,
    private val camera: Camera,
    private val still: ImageCapture,
    private val frames: GroupPhotoCameraFrames,
    val isFrontFacing: Boolean,
) {
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private var pendingCapture: PendingCapture? = null
    private var widenFailed = false

    val canWiden: Boolean
        get() {
            val zoom = camera.cameraInfo.zoomState.value ?: return false
            return !widenFailed && frames.canAnalyze(SystemClock.elapsedRealtime()) &&
                pendingCapture == null && zoom.zoomRatio - zoom.minZoomRatio > 0.01f
        }

    fun widen(): Boolean {
        val zoom = camera.cameraInfo.zoomState.value ?: return false
        if (!canWiden) return false
        frames.startZoom()
        val future = camera.cameraControl.setZoomRatio(zoom.minZoomRatio)
        future.addListener({
            try {
                future.get()
            } catch (failure: Exception) {
                widenFailed = true
                Log.w(GROUP_PHOTO_CAMERA_TAG, "Unable to widen the group photo view", failure)
            } finally {
                frames.finishZoom()
            }
        }, mainExecutor)
        return true
    }

    fun capture(onResult: (Result<Uri>) -> Unit) {
        if (pendingCapture != null || !frames.canAnalyze(SystemClock.elapsedRealtime())) {
            onResult(Result.failure(IllegalStateException("カメラの準備ができていません。")))
            return
        }
        val uri = try {
            ChatCameraCapture.create(context)
        } catch (failure: Exception) {
            onResult(Result.failure(failure))
            return
        }
        val output = try {
            context.contentResolver.openOutputStream(uri)
                ?: throw IOException("撮影した写真の保存先を開けませんでした。")
        } catch (failure: Exception) {
            ChatCameraCapture.delete(context, uri)
            onResult(Result.failure(failure))
            return
        }
        val pending = PendingCapture(uri, output)
        pendingCapture = pending
        val generation = frames.generation()

        fun finish(failure: Throwable? = null) {
            if (pendingCapture !== pending) return
            pendingCapture = null
            val result = runCatching {
                output.close()
                if (failure != null) throw failure
                if (frames.generation() != generation) throw IOException("撮影が中断されました。")
                if (!ChatCameraCapture.isReady(context, uri)) throw IOException("撮影した写真を読み込めませんでした。")
                uri
            }
            if (result.isFailure) ChatCameraCapture.delete(context, uri)
            onResult(result)
        }

        try {
            val options = ImageCapture.OutputFileOptions.Builder(output).build()
            still.takePicture(options, mainExecutor, object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) = finish()

                override fun onError(exception: ImageCaptureException) = finish(exception)
            })
        } catch (failure: Exception) {
            finish(failure)
        }
    }

    fun discardPendingCapture() {
        val pending = pendingCapture ?: return
        pendingCapture = null
        runCatching { pending.output.close() }
        ChatCameraCapture.delete(context, pending.uri)
    }

    private class PendingCapture(val uri: Uri, val output: OutputStream)
}
