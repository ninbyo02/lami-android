package io.github.ninbyo02.lami.util

import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

internal class ChatCameraFileProvider : FileProvider()

internal class TakeChatPicture : ActivityResultContracts.TakePicture() {
    override fun createIntent(context: Context, input: Uri): Intent =
        super.createIntent(context, input).apply {
            clipData = ClipData.newRawUri("LAMI photo", input)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
}

internal object ChatCameraCapture {
    private const val CACHE_DIRECTORY = "chat_camera"
    private const val FILE_PREFIX = "capture_"
    private const val SCREEN_PREFIX = "capture_screen_"
    private const val FILE_SUFFIX = ".jpg"
    private val captureName = Regex("${FILE_PREFIX}[A-Za-z0-9_-]+${Regex.escape(FILE_SUFFIX)}")

    fun create(context: Context): Uri = create(context, FILE_PREFIX)

    private fun create(context: Context, prefix: String): Uri {
        val directory = captureDirectory(context)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("撮影した写真の保存先を作成できませんでした。")
        }
        val file = File.createTempFile(prefix, FILE_SUFFIX, directory)
        return try {
            FileProvider.getUriForFile(context, authority(context), file)
        } catch (failure: RuntimeException) {
            file.delete()
            throw failure
        }
    }

    fun owns(context: Context, uri: Uri): Boolean = captureFile(context, uri) != null

    fun isAssistantScreen(context: Context, uri: Uri): Boolean =
        captureFile(context, uri)?.name?.startsWith(SCREEN_PREFIX) == true

    /** Use the existing private image attachment directory and its normal cleanup path. */
    fun saveAssistantScreen(context: Context, bitmap: Bitmap): Uri {
        require(!bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0)
        val uri = create(context, SCREEN_PREFIX)
        try {
            checkNotNull(captureFile(context, uri)).outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, output)) { "Screen image encoding failed" }
            }
            return uri
        } catch (failure: Throwable) {
            delete(context, uri)
            throw failure
        }
    }

    fun saveJpeg(context: Context, jpeg: ByteArray): Uri {
        require(jpeg.isNotEmpty())
        val uri = create(context)
        try {
            checkNotNull(captureFile(context, uri)).writeBytes(jpeg)
            return uri
        } catch (failure: Exception) {
            delete(context, uri)
            throw failure
        }
    }

    fun isReady(context: Context, uri: Uri): Boolean {
        val file = captureFile(context, uri) ?: return false
        if (!file.isFile || file.length() == 0L) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        return bounds.outWidth > 0 && bounds.outHeight > 0
    }

    fun delete(context: Context, uri: Uri): Boolean = captureFile(context, uri)?.delete() == true

    private fun captureFile(context: Context, uri: Uri): File? {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority != authority(context)) return null
        if (uri.query != null || uri.fragment != null) return null
        val segments = uri.pathSegments
        if (segments.size != 2 || segments[0] != CACHE_DIRECTORY) return null
        val name = segments[1].takeIf(captureName::matches) ?: return null
        return captureDirectory(context).resolve(name)
    }

    private fun captureDirectory(context: Context): File = context.cacheDir.resolve(CACHE_DIRECTORY)

    private fun authority(context: Context): String = "${context.packageName}.chat-camera"
}
