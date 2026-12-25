package io.github.ninbyo02.lami.ui.screens.home

import android.util.Size
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
internal fun DrinkMenuCamera(onPhoto: (ImageProxy) -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val capture by rememberUpdatedState(onPhoto)
    val executor = remember(context) { ContextCompat.getMainExecutor(context) }
    val preview = remember(context) {
        PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
    }
    val controller = remember(context) {
        LifecycleCameraController(context).apply {
            setEnabledUseCases(CameraController.IMAGE_CAPTURE)
            imageCaptureResolutionSelector = ResolutionSelector.Builder().setResolutionStrategy(
                ResolutionStrategy(Size(2400, 1800), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
            ).build()
        }
    }
    var attached by remember { mutableStateOf(false) }
    var streaming by remember { mutableStateOf(false) }
    var capturing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    DisposableEffect(preview, controller, lifecycle) {
        attached = true
        val stream = Observer<PreviewView.StreamState> { state ->
            streaming = state == PreviewView.StreamState.STREAMING
        }
        preview.previewStreamState.observe(lifecycle, stream)
        try {
            preview.controller = controller
            controller.bindToLifecycle(lifecycle)
            val initialization = controller.initializationFuture
            initialization.addListener({
                if (attached && runCatching { initialization.get() }.isFailure) {
                    error = "カメラを起動できませんでした。"
                }
            }, executor)
        } catch (_: Exception) {
            error = "カメラを起動できませんでした。"
        }
        onDispose {
            attached = false
            preview.previewStreamState.removeObserver(stream)
            preview.controller = null
            controller.unbind()
        }
    }

    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(error ?: "品名と価格が読める距離で、メニューを枠に収めてください。")
        AndroidView(factory = { preview }, modifier = Modifier.weight(1f).fillMaxWidth().testTag("drink-menu-preview"))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onBack) { Text("戻る") }
            Button(
                onClick = {
                    capturing = true
                    error = null
                    try {
                        controller.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
                            override fun onCaptureSuccess(image: ImageProxy) {
                                if (attached) capture(image) else image.close()
                            }

                            override fun onError(exception: ImageCaptureException) {
                                if (attached) {
                                    capturing = false
                                    error = "撮影できませんでした。もう一度お試しください。"
                                }
                            }
                        })
                    } catch (_: IllegalStateException) {
                        capturing = false
                        error = "カメラの準備ができていません。もう一度お試しください。"
                    }
                },
                enabled = streaming && !capturing,
                modifier = Modifier.testTag("drink-menu-shutter"),
            ) { Text("撮影") }
        }
    }
}
