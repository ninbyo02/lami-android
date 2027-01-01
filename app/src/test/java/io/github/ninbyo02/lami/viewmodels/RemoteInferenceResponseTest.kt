package io.github.ninbyo02.lami.viewmodels

import java.util.concurrent.CancellationException
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteInferenceResponseTest {
    @Test
    fun `reads UTF-8 lines with a BOM mixed line endings and an unterminated final line`() {
        val text = "\uFEFFあ\r\nabc\r\n\rxy\n終"
        val budget = RemoteInferenceResponseBudget(text.toByteArray().size.toLong())
        TrackingBody(text, chunkBytes = 2L).use { body ->
            val response = RemoteInferenceResponse(body, budget, maxLineBytes = 3L)
            assertEquals("あ", response.readLine())
            assertEquals("abc", response.readLine())
            assertEquals("", response.readLine())
            assertEquals("xy", response.readLine())
            assertEquals("終", response.readLine())
            assertNull(response.readLine())
            assertEquals(0L, budget.remainingBytes)
        }
    }

    @Test
    fun `rejects an oversized multibyte line before reading its end`() {
        TrackingBody("あいうえお\n", chunkBytes = 2L).use { body ->
            val response = RemoteInferenceResponse(body, maxLineBytes = 5L)
            assertTooLarge { response.readLine() }
            assertEquals(6L, body.bytesRead)
        }
    }

    @Test
    fun `counts separators and ignored lines toward a budget shared across responses`() {
        val budget = RemoteInferenceResponseBudget(maxBytes = 7L)
        TrackingBody(":ok\r\n").use { body ->
            val response = RemoteInferenceResponse(body, budget)
            assertEquals(":ok", response.readLine())
            assertNull(response.readLine())
        }
        assertEquals(2L, budget.remainingBytes)
        TrackingBody("\n\n\n").use { body ->
            val response = RemoteInferenceResponse(body, budget)
            assertEquals("", response.readLine())
            assertEquals("", response.readLine())
            assertTooLarge { response.readLine() }
        }
    }

    @Test
    fun `closes an oversized declared response without reading data`() {
        val body = TrackingBody("data", declaredLength = 4L)
        assertTooLarge {
            callReturning(body).useInferenceResponse({ }) { response ->
                RemoteInferenceResponse(requireNotNull(response.body), RemoteInferenceResponseBudget(maxBytes = 3L))
            }
        }
        assertEquals(0L, body.bytesRead)
        assertTrue(body.closed)
    }

    @Test
    fun `bounds an unknown length text response and accepts an exact fit`() {
        val text = "あ"
        TrackingBody(text, chunkBytes = 2L).use { body ->
            val response = RemoteInferenceResponse(body, RemoteInferenceResponseBudget(maxBytes = 3L))
            assertEquals(text, response.readText())
        }
        TrackingBody("${text}b", chunkBytes = 2L).use { body ->
            val response = RemoteInferenceResponse(body, RemoteInferenceResponseBudget(maxBytes = 3L))
            assertTooLarge { response.readText() }
        }
    }

    @Test
    fun `closes the response when the generation is cancelled immediately after execute`() {
        val body = TrackingBody("unused response")
        val cancelled = CancellationException("remote request stopped")

        val failure = assertThrows(CancellationException::class.java) {
            callReturning(body).useInferenceResponse({ throw cancelled }) {
                error("A cancelled response must not be read")
            }
        }

        assertSame(cancelled, failure)
        assertEquals(0L, body.bytesRead)
        assertTrue(body.closed)
    }

    private fun assertTooLarge(read: () -> Unit) {
        val failure = assertThrows(RemoteResponseException::class.java) { read() }
        assertEquals(RemoteResponseException.Reason.RESPONSE_TOO_LARGE, failure.reason)
    }

    private fun callReturning(body: ResponseBody): Call = OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body).build()
        }.build().newCall(Request.Builder().url("http://localhost/").build())

    private class TrackingBody(
        text: String,
        private val declaredLength: Long = -1L,
        private val chunkBytes: Long = 8L,
    ) : ResponseBody() {
        var closed = false
            private set
        var bytesRead = 0L
            private set

        private val stream = object : ForwardingSource(Buffer().writeUtf8(text)) {
            override fun read(sink: Buffer, byteCount: Long): Long =
                super.read(sink, minOf(byteCount, chunkBytes)).also { count ->
                    if (count > 0L) bytesRead += count
                }

            override fun close() {
                closed = true
                super.close()
            }
        }.buffer()

        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = declaredLength
        override fun source() = stream
    }
}
