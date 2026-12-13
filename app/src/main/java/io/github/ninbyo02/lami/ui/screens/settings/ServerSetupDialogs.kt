package io.github.ninbyo02.lami.ui.screens.settings

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.ImageDecoder
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ServerSetupScannerDialog(onRead: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var hasCameraPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var message by remember { mutableStateOf("") }
    var readingImage by remember { mutableStateOf(false) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCameraPermission = granted
    }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            readingImage = true
            scope.launch {
                try {
                    val text = withContext(Dispatchers.IO) {
                        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                            val size = info.size
                            val longSide = maxOf(size.width, size.height)
                            if (longSide > 1600) {
                                decoder.setTargetSize((size.width * 1600 / longSide).coerceAtLeast(1),
                                    (size.height * 1600 / longSide).coerceAtLeast(1))
                            }
                        }
                        try {
                            val pixels = IntArray(bitmap.width * bitmap.height)
                            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                            readQr(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))
                        } finally {
                            bitmap.recycle()
                        }
                    }
                    if (text == null) message = "画像からQRを読み取れませんでした。" else onRead(text)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    message = "画像を開けませんでした。"
                } finally {
                    readingImage = false
                }
            }
        }
    }
    LaunchedEffect(Unit) {
        if (!hasCameraPermission) askCamera.launch(Manifest.permission.CAMERA)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("QRでPCを追加") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("PCのセットアップで表示したQRを読み取ってください。")
                if (hasCameraPermission && !readingImage) {
                    ServerSetupCamera(onRead = onRead, onError = { message = "カメラを利用できませんでした。" })
                }
                if (message.isNotBlank()) Text(message)
            }
        },
        confirmButton = {
            TextButton(onClick = { message = ""; pickImage.launch("image/*") }, enabled = !readingImage) {
                Text("QR画像を選ぶ")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}

@Composable
private fun ServerSetupCamera(onRead: (String) -> Unit, onError: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val read by rememberUpdatedState(onRead)
    val error by rememberUpdatedState(onError)
    val view = remember(context) {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
    }
    AndroidView(factory = { view }, modifier = Modifier.fillMaxWidth().height(230.dp))
    DisposableEffect(view, owner) {
        val main = ContextCompat.getMainExecutor(context)
        val executor = Executors.newSingleThreadExecutor()
        val active = AtomicBoolean(true)
        var delivered = false
        var provider: ProcessCameraProvider? = null
        val preview = Preview.Builder().build()
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(
                ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
            ).build())
            .build()
        analysis.setAnalyzer(executor) { frame ->
            val text = frame.use { image ->
                if (delivered || !active.get()) return@use null
                val plane = image.planes[0]
                val buffer = plane.buffer.duplicate()
                val width = image.width
                val height = image.height
                val luma = ByteArray(width * height)
                for (row in 0 until height) {
                    buffer.position(row * plane.rowStride)
                    buffer.get(luma, row * width, width)
                }
                readQr(PlanarYUVLuminanceSource(luma, width, height, 0, 0, width, height, false))
            }
            if (text != null) {
                delivered = true
                main.execute { if (active.get()) read(text) }
            }
        }
        try {
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                if (active.get()) {
                    try {
                        val cameraProvider = future.get()
                        provider = cameraProvider
                        val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                            CameraSelector.DEFAULT_BACK_CAMERA
                        } else CameraSelector.DEFAULT_FRONT_CAMERA
                        preview.setSurfaceProvider(view.surfaceProvider)
                        cameraProvider.bindToLifecycle(owner, selector, preview, analysis)
                    } catch (_: Exception) {
                        error()
                    }
                }
            }, main)
        } catch (_: Exception) {
            error()
        }
        onDispose {
            active.set(false)
            analysis.clearAnalyzer()
            provider?.unbind(preview, analysis)
            executor.shutdown()
        }
    }
}

private fun readQr(source: LuminanceSource): String? = try {
    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
} catch (_: ReaderException) {
    null
}

@Composable
internal fun ServerSetupServiceDialog(
    setup: ServerSetupRegistration,
    busy: Boolean,
    notice: String,
    onConfirm: (List<ServerSetupService>) -> Unit,
    onDismiss: () -> Unit,
) {
    var checked by remember(setup.bridge) { mutableStateOf(setup.services.toSet()) }
    val selected = setup.services.filter { it in checked }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("登録するバックエンド") },
        text = {
            Column {
                Text(setup.name, style = MaterialTheme.typography.titleSmall)
                if (notice.isNotBlank()) Text(notice)
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    setup.services.forEach { service ->
                        ListItem(
                            modifier = Modifier.toggleable(service in checked, enabled = !busy, role = Role.Checkbox) { include ->
                                checked = if (include) checked + service else checked - service
                            },
                            headlineContent = { Text(service.provider.displayName) },
                            supportingContent = { Text(service.connection.baseUrl) },
                            leadingContent = { Checkbox(service in checked, enabled = !busy, onCheckedChange = null) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(enabled = selected.isNotEmpty() && !busy, onClick = { onConfirm(selected) }) {
                Text(if (busy) "接続を確認中…" else "接続を確認して登録")
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("キャンセル") } },
    )
}
