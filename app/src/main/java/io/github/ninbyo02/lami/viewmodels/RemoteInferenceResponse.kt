package io.github.ninbyo02.lami.viewmodels

import okhttp3.Call
import okhttp3.Response
import okhttp3.ResponseBody
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8

internal const val REMOTE_INFERENCE_MAX_RESPONSE_BYTES = 8L * 1024 * 1024
internal const val REMOTE_INFERENCE_MAX_LINE_BYTES = 1024L * 1024

private val utf8Bom = "efbbbf".decodeHex()
private val lineBreaks = "\r\n".encodeUtf8()
private val carriageReturn = '\r'.code.toByte()
private val lineFeed = '\n'.code.toByte()

internal inline fun <T> Call.useInferenceResponse(
    ensureActive: () -> Unit,
    block: (Response) -> T,
): T = execute().use { response ->
    ensureActive()
    block(response)
}

internal class RemoteInferenceResponseBudget(
    maxBytes: Long = REMOTE_INFERENCE_MAX_RESPONSE_BYTES,
) {
    var remainingBytes: Long = maxBytes
        private set

    fun checkSize(byteCount: Long) {
        if (byteCount > remainingBytes) throw responseTooLarge()
    }

    fun consume(byteCount: Long) {
        checkSize(byteCount)
        remainingBytes -= byteCount
    }
}

/** Reads a response body within its owning Response.use block. */
internal class RemoteInferenceResponse(
    private val body: ResponseBody,
    private val budget: RemoteInferenceResponseBudget = RemoteInferenceResponseBudget(),
    private val maxLineBytes: Long = REMOTE_INFERENCE_MAX_LINE_BYTES,
) {
    private val source = body.source()
    private var firstLine = true
    private var skipLineFeed = false

    init {
        budget.checkSize(body.contentLength())
    }

    /** Bounds each UTF-8 NDJSON or SSE line before decoding it, including lines the parser skips. */
    fun readLine(): String? {
        if (firstLine) {
            firstLine = false
            if (source.rangeEquals(0L, utf8Bom)) {
                budget.consume(utf8Bom.size.toLong())
                source.skip(utf8Bom.size.toLong())
            }
        }
        if (skipLineFeed && source.request(1L) && source.buffer[0L] == lineFeed) {
            budget.consume(1L)
            source.skip(1L)
        }
        skipLineFeed = false

        val buffer = source.buffer
        var scannedBytes = 0L
        // Scan the buffered bytes once and ask for another segment only when needed.
        while (source.request(scannedBytes + 1L)) {
            val lineBreak = buffer.indexOfElement(lineBreaks, scannedBytes)
            val lineBytes = if (lineBreak >= 0L) lineBreak else buffer.size
            if (lineBytes > maxLineBytes) throw responseTooLarge()
            if (lineBreak >= 0L) {
                budget.consume(lineBytes + 1L)
                val line = source.readUtf8(lineBytes)
                skipLineFeed = source.readByte() == carriageReturn
                return line
            }
            budget.checkSize(lineBytes)
            scannedBytes = lineBytes
        }

        if (scannedBytes == 0L) return null
        budget.consume(scannedBytes)
        return source.readUtf8(scannedBytes)
    }

    fun readText(): String {
        if (source.request(budget.remainingBytes + 1L)) throw responseTooLarge()
        budget.consume(source.buffer.size)
        return body.charStream().readText()
    }
}

private fun responseTooLarge() = RemoteResponseException(RemoteResponseException.Reason.RESPONSE_TOO_LARGE)
