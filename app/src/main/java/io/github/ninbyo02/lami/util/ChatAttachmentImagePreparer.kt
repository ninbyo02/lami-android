package io.github.ninbyo02.lami.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal object ChatAttachmentImagePreparer {
    const val MAX_ATTACHMENTS = 10
    private const val MAX_LONG_EDGE_PX = 1280

    suspend fun prepare(
        context: Context,
        attachmentUris: List<Uri>,
        persistent: Boolean = false,
    ): List<File> {
        val files = mutableListOf<File>()
        try {
            return withContext(Dispatchers.IO) {
                require(attachmentUris.size <= MAX_ATTACHMENTS) { "Too many attachment images" }
                if (attachmentUris.isEmpty()) return@withContext emptyList()
                val directory = attachmentDirectory(context, persistent)
                attachmentUris.forEach { uri ->
                    currentCoroutineContext().ensureActive()
                    val bitmap = decodeScaled(context, uri, MAX_LONG_EDGE_PX)
                    try {
                        currentCoroutineContext().ensureActive()
                        val file = File.createTempFile("att_", ".jpg", directory)
                        files += file
                        file.outputStream().use { output ->
                            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) { "Image encoding failed" }
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
                currentCoroutineContext().ensureActive()
                files.toList()
            }
        } catch (failure: Throwable) {
            // Cancellation can discard the IO result before the caller receives the files.
            if (files.isNotEmpty()) {
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) { files.forEach(File::delete) }
                }
            }
            throw failure
        }
    }

    suspend fun saveCapturedJpegs(context: Context, images: List<ByteArray>): List<File> {
        require(images.size <= MAX_ATTACHMENTS)
        // A live turn can contain only the recognized question when its camera is off.
        if (images.isEmpty()) return emptyList()
        val directory = attachmentDirectory(context, persistent = true)
        val files = mutableListOf<File>()
        try {
            for (jpeg in images) {
                currentCoroutineContext().ensureActive()
                require(jpeg.isNotEmpty())
                val file = File.createTempFile("att_", ".jpg", directory)
                files += file
                file.writeBytes(jpeg)
            }
            return files
        } catch (failure: Throwable) {
            files.forEach(File::delete)
            throw failure
        }
    }

    private fun attachmentDirectory(context: Context, persistent: Boolean): File {
        val directory = if (persistent) context.filesDir.resolve("chat_attachments") else context.cacheDir.resolve("attachments")
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory) { "Attachment directory unavailable" }
        return directory
    }

    fun decodeScaled(context: Context, uri: Uri, maxLongEdgePx: Int): Bitmap {
        // ImageDecoder applies EXIF orientation to both previews and durable JPEGs.
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longEdge = maxOf(info.size.width, info.size.height)
            if (longEdge > maxLongEdgePx) {
                decoder.setTargetSize(
                    (info.size.width.toLong() * maxLongEdgePx / longEdge).toInt().coerceAtLeast(1),
                    (info.size.height.toLong() * maxLongEdgePx / longEdge).toInt().coerceAtLeast(1),
                )
            }
        }
    }
}
