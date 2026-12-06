package io.github.ninbyo02.lami.util

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal object ChatAttachmentVideoPreparer {
    const val MAX_BYTES = 20 * 1024 * 1024
    const val MAX_DURATION_SECONDS = 30
    private const val DIRECTORY = "chat_attachments"
    private const val PREFIX = "video-"
    private const val FORMAT_ERROR = "再生できる MP4 動画を選択してください"
    private const val SIZE_ERROR = "動画は 20 MB 以下にしてください"
    private const val DURATION_ERROR = "動画は ${MAX_DURATION_SECONDS} 秒以内にしてください"
    private const val MAX_DURATION_US = MAX_DURATION_SECONDS * 1_000_000L
    private val mp4Brands = setOf("isom", "mp41", "mp42", "avc1", "M4V ", "MSNV", "dash")

    class InvalidAttachmentException(message: String, cause: Throwable? = null) : IOException(message, cause)

    fun isPreparedFile(file: File): Boolean =
        file.parentFile?.name == DIRECTORY && file.name.startsWith(PREFIX) && file.extension == "mp4"

    fun displayName(file: File): String? =
        file.takeIf(::isPreparedFile)?.name?.substringAfter('_', "")?.takeIf(String::isNotBlank)

    suspend fun prepare(context: Context, attachmentUri: Uri): File {
        var savedFile: File? = null
        try {
            return withContext(Dispatchers.IO) {
                val directory = context.filesDir.resolve(DIRECTORY)
                if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
                    throw InvalidAttachmentException("動画の保存先を作成できません")
                }
                val file = File.createTempFile(PREFIX, "_${displayName(context, attachmentUri)}", directory)
                savedFile = file
                copyVideo(context, attachmentUri, file)
                validateVideo(file)
                currentCoroutineContext().ensureActive()
                file
            }
        } catch (failure: Throwable) {
            withContext(Dispatchers.IO + NonCancellable) { savedFile?.delete() }
            throw failure
        }
    }

    private suspend fun copyVideo(context: Context, uri: Uri, file: File) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw InvalidAttachmentException("動画を読み込めませんでした")
        input.use { source ->
            file.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val size = source.read(buffer, 0, minOf(buffer.size, MAX_BYTES - total + 1))
                    if (size < 0) break
                    total += size
                    if (total > MAX_BYTES) throw InvalidAttachmentException(SIZE_ERROR)
                    output.write(buffer, 0, size)
                }
            }
        }
    }

    fun displayName(context: Context, uri: Uri): String {
        val displayName = if (uri.scheme == "content") {
            try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            } catch (_: RuntimeException) {
                null
            }
        } else {
            null
        }
        val baseName = (displayName ?: uri.lastPathSegment).orEmpty().substringBeforeLast('.')
            .map { if (it.isISOControl() || it == '/' || it == '\\') '_' else it }
            .joinToString("").take(50).ifBlank { "動画" }
        return "$baseName.mp4"
    }

    private suspend fun validateVideo(file: File) {
        // An actual video track is required because MP4 file-type boxes also appear in audio-only files.
        if (!hasMp4FileType(file)) throw InvalidAttachmentException(FORMAT_ERROR)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val videoTrack = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw InvalidAttachmentException(FORMAT_ERROR)
            val durationUs = extractor.getTrackFormat(videoTrack).getLong(MediaFormat.KEY_DURATION, 0L)
            if (durationUs > MAX_DURATION_US) throw InvalidAttachmentException(DURATION_ERROR)
            extractor.selectTrack(videoTrack)
            if (extractor.sampleTrackIndex != videoTrack || extractor.sampleSize <= 0) {
                throw InvalidAttachmentException(FORMAT_ERROR)
            }
            // Some fragmented files do not declare the duration in the track format.
            if (durationUs <= 0) {
                while (extractor.sampleTrackIndex >= 0) {
                    currentCoroutineContext().ensureActive()
                    if (extractor.sampleTime > MAX_DURATION_US) throw InvalidAttachmentException(DURATION_ERROR)
                    if (!extractor.advance()) break
                }
            }
        } catch (failure: InvalidAttachmentException) {
            throw failure
        } catch (failure: IOException) {
            throw InvalidAttachmentException(FORMAT_ERROR, failure)
        } catch (failure: IllegalArgumentException) {
            throw InvalidAttachmentException(FORMAT_ERROR, failure)
        } finally {
            extractor.release()
        }
    }

    private fun hasMp4FileType(file: File): Boolean = RandomAccessFile(file, "r").use { input ->
        if (input.length() < 16) return@use false
        val boxSize = Integer.toUnsignedLong(input.readInt())
        if (input.readInt() != 0x66747970 || boxSize !in 16..minOf(input.length(), 4096L) || boxSize % 4 != 0L) {
            return@use false
        }
        val majorBrand = input.readBrand()
        input.skipBytes(4) // Minor version.
        val compatibleBrands = List(((boxSize - 16) / 4).toInt()) { input.readBrand() }
        (listOf(majorBrand) + compatibleBrands).any { brand ->
            brand in mp4Brands ||
                brand.length == 4 && brand.startsWith("iso") && brand.last() in '2'..'9'
        }
    }

    private fun RandomAccessFile.readBrand(): String =
        ByteArray(4).also(::readFully).toString(Charsets.US_ASCII)
}
