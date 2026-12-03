package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.Tasks
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.suspendCancellableCoroutine

internal class GroupPhotoVision(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor()
    private val closed = AtomicBoolean()
    private val previewPending = AtomicBoolean()

    // The worker owns both model instances and closes them after its last job.
    private var faceDetector: FaceDetector? = null
    private var personDetector: ObjectDetector? = null

    /** Takes ownership of the frame. Results are delivered off the main thread. */
    fun analyze(image: ImageProxy, onResult: (Result<GroupPhotoFrame>) -> Unit) {
        val timeMs = SystemClock.elapsedRealtime()
        if (closed.get() || !previewPending.compareAndSet(false, true)) {
            image.close()
            return
        }
        val bitmap = try {
            image.use { it.toAnalysisBitmap() }
        } catch (failure: Exception) {
            previewPending.set(false)
            if (!closed.get()) onResult(Result.failure(failure))
            return
        }

        try {
            worker.execute {
                val result = try {
                    if (closed.get()) return@execute
                    runCatching { detect(bitmap, timeMs) }
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    previewPending.set(false)
                }
                if (!closed.get()) onResult(result)
            }
        } catch (failure: RejectedExecutionException) {
            bitmap.recycle()
            previewPending.set(false)
            if (!closed.get()) onResult(Result.failure(failure))
        }
    }

    suspend fun analyzePhoto(uri: Uri): GroupPhotoFrame = suspendCancellableCoroutine { continuation ->
        try {
            worker.execute {
                if (!continuation.isActive) return@execute
                if (closed.get()) {
                    continuation.cancel()
                    return@execute
                }
                val result = runCatching {
                    val timeMs = SystemClock.elapsedRealtime()
                    val source = ImageDecoder.createSource(appContext.contentResolver, uri)
                    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                        val size = info.size
                        val scale = analysisScale(size.width, size.height, PHOTO_LONG_EDGE)
                        if (scale < 1f) {
                            decoder.setTargetSize(
                                (size.width * scale).toInt().coerceAtLeast(1),
                                (size.height * scale).toInt().coerceAtLeast(1),
                            )
                        }
                    }
                    try {
                        detect(bitmap, timeMs)
                    } finally {
                        if (!bitmap.isRecycled) bitmap.recycle()
                    }
                }
                continuation.resumeWith(result)
            }
        } catch (failure: RejectedExecutionException) {
            continuation.resumeWith(Result.failure(failure))
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        worker.execute {
            try {
                faceDetector?.close()
            } finally {
                personDetector?.close()
            }
        }
        worker.shutdown()
    }

    private fun detect(bitmap: Bitmap, timeMs: Long): GroupPhotoFrame {
        val width = bitmap.width
        val height = bitmap.height
        val faces = faceDetector ?: FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setMinFaceSize(0.05f)
                .build(),
        ).also { faceDetector = it }
        val people = personDetector ?: ObjectDetector.createFromOptions(
            appContext,
            ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(PERSON_MODEL).build())
                .setCategoryAllowlist(listOf("person"))
                .setScoreThreshold(0.35f)
                .build(),
        ).also { personDetector = it }

        val faceBoxes = Tasks.await(faces.process(InputImage.fromBitmap(bitmap, 0))).mapNotNull { face ->
            RectF(face.boundingBox).toGroupPhotoBox(width, height)
        }
        // Closing the MPImage releases its bitmap, so use it after face detection completes.
        val personBoxes = BitmapImageBuilder(bitmap).build().use { image ->
            people.detect(image).detections().mapNotNull { person ->
                person.boundingBox().toGroupPhotoBox(width, height)
            }
        }
        return GroupPhotoFrame(faceBoxes, personBoxes, timeMs)
    }

    private fun ImageProxy.toAnalysisBitmap(): Bitmap {
        val original = toBitmap()
        try {
            val crop = Rect(cropRect)
            check(crop.intersect(0, 0, original.width, original.height))
            val scale = analysisScale(crop.width(), crop.height(), PREVIEW_LONG_EDGE)
            val transform = Matrix().apply {
                setRotate(imageInfo.rotationDegrees.toFloat())
                postScale(scale, scale)
            }
            return Bitmap.createBitmap(
                original, crop.left, crop.top, crop.width(), crop.height(), transform, true,
            ).also { if (it !== original) original.recycle() }
        } catch (failure: Exception) {
            original.recycle()
            throw failure
        }
    }

    private fun RectF.toGroupPhotoBox(width: Int, height: Int): GroupPhotoBox? {
        if (isEmpty || right <= 0f || bottom <= 0f || left >= width || top >= height) return null
        return GroupPhotoBox(left / width, top / height, right / width, bottom / height)
    }

    private fun analysisScale(width: Int, height: Int, longEdge: Int): Float =
        (longEdge.toFloat() / maxOf(width, height)).coerceAtMost(1f)

    private companion object {
        const val PERSON_MODEL = "group_photo/efficientdet_lite0.tflite"
        const val PREVIEW_LONG_EDGE = 1280
        const val PHOTO_LONG_EDGE = 2048
    }
}
