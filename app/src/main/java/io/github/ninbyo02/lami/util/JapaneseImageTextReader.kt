package io.github.ninbyo02.lami.util

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

internal suspend fun readJapaneseImageText(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    recognizeJapaneseTextOwned(ChatAttachmentImagePreparer.decodeScaled(context, uri, 2400)).text
}

internal suspend fun recognizeJapaneseTextOwned(bitmap: Bitmap): Text {
    val recognizer = try {
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    } catch (failure: Exception) {
        bitmap.recycle()
        throw failure
    }
    return suspendCancellableCoroutine { continuation ->
        // The ML Kit task can outlive coroutine cancellation and owns the bitmap until it completes.
        try {
            recognizer.process(InputImage.fromBitmap(bitmap, 0)).addOnCompleteListener { task ->
                bitmap.recycle()
                recognizer.close()
                if (continuation.isActive) {
                    if (task.isSuccessful) continuation.resume(task.result)
                    else continuation.resumeWithException(task.exception ?: IllegalStateException("Japanese OCR failed"))
                }
            }
        } catch (failure: Exception) {
            bitmap.recycle()
            recognizer.close()
            if (continuation.isActive) continuation.resumeWithException(failure)
        }
    }
}
