package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.util.ChatAttachmentVideoPreparer
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject

internal const val STREAMED_MP4_DATA = "[mp4-file]"
private const val DATA_FIELD_PREFIX = "\"data\":\""
private val jsonContentType = "application/json".toMediaType()

internal fun JSONObject.toOpenAiCompatibleRequestBody(
    video: File? = null,
    ensureActive: () -> Unit = {},
): RequestBody {
    val json = toString()
    if (video == null) return json.encodeToByteArray().toRequestBody(jsonContentType)

    // Match the data field so the same text in a prompt or history stays intact.
    val field = "$DATA_FIELD_PREFIX$STREAMED_MP4_DATA\""
    val fieldStart = json.indexOf(field)
    check(fieldStart >= 0 && json.indexOf(field, fieldStart + field.length) < 0) {
        "Expected one streamed MP4 data field"
    }
    val dataStart = fieldStart + DATA_FIELD_PREFIX.length
    return Mp4RequestBody(
        json.substring(0, dataStart).encodeToByteArray(),
        json.substring(dataStart + STREAMED_MP4_DATA.length).encodeToByteArray(),
        video,
        ensureActive,
    )
}

private class Mp4RequestBody(
    private val prefix: ByteArray,
    private val suffix: ByteArray,
    private val video: File,
    private val ensureActive: () -> Unit,
) : RequestBody() {
    private val videoLength = video.length().also { length ->
        if (length !in 1L..ChatAttachmentVideoPreparer.MAX_BYTES.toLong()) {
            throw IOException("動画ファイルを読み込めませんでした。")
        }
    }

    override fun contentType() = jsonContentType

    override fun contentLength(): Long = prefix.size + (videoLength + 2) / 3 * 4 + suffix.size

    override fun writeTo(sink: BufferedSink) {
        ensureActive()
        video.inputStream().use { input ->
            if (input.channel.size() != videoLength) throw videoLengthChanged()
            sink.write(prefix)
            // Closing the encoder writes Base64 padding. OkHttp owns the sink.
            val encoded = Base64.getEncoder().wrap(object : OutputStream() {
                override fun write(value: Int) {
                    sink.writeByte(value)
                }

                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    sink.write(bytes, offset, length)
                }
            })
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var remaining = videoLength
            while (remaining > 0) {
                ensureActive()
                val size = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (size == -1) throw videoLengthChanged()
                encoded.write(buffer, 0, size)
                remaining -= size
            }
            ensureActive()
            if (input.read() != -1) throw videoLengthChanged()
            encoded.close()
            sink.write(suffix)
        }
    }

    private fun videoLengthChanged() = IOException("動画ファイルのサイズが変更されました。")
}
