package io.github.ninbyo02.lami.util

import android.content.ClipData
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object HtmlCodeDownload {
    const val MIME_TYPE = "text/html"
    const val ZIP_MIME_TYPE = "application/zip"
    val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/LAMI/"

    fun save(resolver: ContentResolver, code: String, fileName: String? = null): Uri =
        saveDownload(resolver, htmlFileName(fileName), MIME_TYPE) { writeHtml(it, code) }

    fun saveShareArchive(resolver: ContentResolver, code: String, fileName: String?): Uri {
        val entryName = htmlFileName(fileName)
        val archiveName = "${entryName.substringBeforeLast('.')}.zip"
        return saveDownload(resolver, archiveName, ZIP_MIME_TYPE) { output ->
            ZipOutputStream(output).use { archive ->
                archive.putNextEntry(ZipEntry(entryName))
                writeHtml(archive, code)
                archive.closeEntry()
            }
        }
    }

    private fun htmlFileName(fileName: String?): String {
        val displayName = fileName ?: "LAMI_${System.currentTimeMillis()}.html"
        require(displayName.substringAfterLast('.').lowercase() in setOf("html", "htm") &&
            displayName.substringBeforeLast('.', "").isNotBlank() &&
            displayName.none { it == '/' || it == '\\' || it.isISOControl() })
        return displayName
    }

    private fun writeHtml(output: OutputStream, code: String) {
        require(code.isNotBlank())
        // A BOM lets browsers detect UTF-8 even if generated HTML omits <meta charset>.
        if (!code.startsWith('\uFEFF')) output.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
        output.write(code.toByteArray(Charsets.UTF_8))
    }

    // Call on an I/O dispatcher. Publish only after the complete file has been written.
    private fun saveDownload(
        resolver: ContentResolver,
        displayName: String,
        mimeType: String,
        write: (OutputStream) -> Unit,
    ): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Unable to create the HTML download")
        try {
            val output = resolver.openOutputStream(uri, "w")
                ?: throw IOException("Unable to write the HTML download")
            output.use(write)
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

    fun shareIntent(uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
        type = ZIP_MIME_TYPE
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("ZIP", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
