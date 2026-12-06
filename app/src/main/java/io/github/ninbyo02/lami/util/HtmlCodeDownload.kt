package io.github.ninbyo02.lami.util

import android.content.ClipData
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException

internal object HtmlCodeDownload {
    const val MIME_TYPE = "text/html"
    val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/LAMI/"

    // Call on an I/O dispatcher. Publish only after the complete source has been written.
    fun save(resolver: ContentResolver, code: String, fileName: String = "LAMI_${System.currentTimeMillis()}.html"): Uri {
        require(code.isNotBlank())
        require(fileName.endsWith(".html", ignoreCase = true) && fileName.length > 5 &&
            fileName.none { it == '/' || it == '\\' || it == '\u0000' })
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, MIME_TYPE)
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Unable to create the HTML download")
        try {
            val output = resolver.openOutputStream(uri, "w")
                ?: throw IOException("Unable to write the HTML download")
            output.use {
                // A BOM lets browsers detect UTF-8 even if generated HTML omits <meta charset>.
                if (!code.startsWith('\uFEFF')) it.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                it.write(code.toByteArray(Charsets.UTF_8))
            }
            val published = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            if (resolver.update(uri, published, null, null) != 1) {
                throw IOException("Unable to publish the HTML download")
            }
            return uri
        } catch (failure: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw failure
        }
    }

    fun openIntent(uri: Uri): Intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, MIME_TYPE)
        clipData = ClipData.newRawUri("HTML", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
