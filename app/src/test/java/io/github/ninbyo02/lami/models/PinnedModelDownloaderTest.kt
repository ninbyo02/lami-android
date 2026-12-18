package io.github.ninbyo02.lami.models

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PinnedModelDownloaderTest {
    @get:Rule val temp = TemporaryFolder()
    private val payload = "1234567890".toByteArray()
    private fun digest(data: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(data).joinToString("") { "%02x".format(it) }
    private val pin = PinnedModelFile("model.gguf", payload.size.toLong(), digest(payload))
    private val model = ModelPackage("test", "Test", "test/model", "a".repeat(40),
        "https://huggingface.co/test/model", pin, PinnedModelFile("mmproj.gguf", 4, "a".repeat(64)))

    private fun response(request: Request, bytes: ByteArray, code: Int = 200, range: String? = null): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
            .body(bytes.toResponseBody()).apply { range?.let { header("Content-Range", it) } }.build()

    private fun downloader(handler: (Request) -> Response) = PinnedModelDownloader(
        OkHttpClient.Builder().addInterceptor { handler(it.request()) }.build(),
    )

    @Test fun completeFileIsVerifiedAndReused() = runBlocking {
        val dir = temp.newFolder().canonicalFile
        var calls = 0
        val downloader = downloader { request ->
            calls++
            assertEquals("https://huggingface.co/test/model/resolve/" + "a".repeat(40) + "/model.gguf", request.url.toString())
            response(request, payload)
        }
        assertArrayEquals(payload, downloader.fetch(model, pin, dir, {}, { _, _ -> }).file.readBytes())
        assertArrayEquals(payload, downloader.fetch(model, pin, dir, {}, { _, _ -> }).file.readBytes())
        assertEquals(1, calls)
    }

    @Test fun validRangeResumesWithoutRepeatingPrefix() = runBlocking {
        val dir = temp.newFolder().canonicalFile
        dir.resolve(pin.name + ".part").writeBytes(payload.copyOfRange(0, 4))
        val downloader = downloader { request ->
            assertEquals("bytes=4-", request.header("Range"))
            response(request, payload.copyOfRange(4, payload.size), 206, "bytes 4-9/10")
        }
        assertArrayEquals(payload, downloader.fetch(model, pin, dir, {}, { _, _ -> }).file.readBytes())
    }

    @Test fun ignoredRangeRestartsWithoutAppending() = runBlocking {
        val dir = temp.newFolder().canonicalFile
        dir.resolve(pin.name + ".part").writeBytes(byteArrayOf(1,2,3))
        val downloader = downloader { request -> response(request, payload) }
        assertArrayEquals(payload, downloader.fetch(model, pin, dir, {}, { _, _ -> }).file.readBytes())
    }

    @Test fun wrongContentRangeIsRejectedAndPrefixRemains() = runBlocking {
        val dir = temp.newFolder().canonicalFile
        val part = dir.resolve(pin.name + ".part")
        part.writeBytes(payload.copyOfRange(0, 4))
        val downloader = downloader { request -> response(request, payload.copyOfRange(4, 10), 206, "bytes 3-8/10") }
        assertTrue(runCatching { downloader.fetch(model, pin, dir, {}, { _, _ -> }) }.isFailure)
        assertEquals(4L, part.length())
    }

    @Test fun wrongHashNeverBecomesADownloadedFile() = runBlocking {
        val dir = temp.newFolder().canonicalFile
        val downloader = downloader { request -> response(request, ByteArray(10)) }
        assertTrue(runCatching { downloader.fetch(model, pin, dir, {}, { _, _ -> }) }.exceptionOrNull() is IOException)
        assertFalse(dir.resolve(pin.name + ".part").exists())
    }

    @Test fun oversizedAndTruncatedResponsesAreRejected() = runBlocking {
        val dir = temp.newFolder().canonicalFile
        for (data in listOf(ByteArray(11), ByteArray(9))) {
            val downloader = downloader { request -> response(request, data) }
            assertTrue(runCatching { downloader.fetch(model, pin, dir, {}, { _, _ -> }) }.isFailure)
        }
    }

    @Test fun cancellingTransferCancelsBlockingHttpCall() = runBlocking {
        val dir = temp.newFolder().canonicalFile
        val reachedNetwork = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val downloader = PinnedModelDownloader(OkHttpClient.Builder().addInterceptor { chain ->
            reachedNetwork.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(5)
            cancelled.set(chain.call().isCanceled())
            throw IOException("interrupted test call")
        }.build())
        val transfer = async(Dispatchers.IO) { downloader.fetch(model, pin, dir, {}, { _, _ -> }) }
        assertTrue(withContext(Dispatchers.IO) { reachedNetwork.await(5, TimeUnit.SECONDS) })
        withTimeout(3_000) { transfer.cancelAndJoin() }
        assertTrue(cancelled.get())
        assertFalse(dir.resolve(pin.name + ".part").exists())
    }

    @Test fun onlyOwnProjectorCanBeRequested() {
        assertEquals(listOf(pin), model.files(false))
        assertEquals(listOf(pin, model.projector), model.files(true))
        assertTrue(runCatching { model.url(PinnedModelFile("other.gguf", 4, "b".repeat(64))) }.isFailure)
        assertTrue(runCatching { PinnedModelFile("../escape", 1, "a".repeat(64)) }.isFailure)
    }

    @Test fun networkPolicyStopsBeforeCreatingNetworkRequest() = runBlocking {
        val dir = temp.newFolder().canonicalFile
        val downloader = downloader { error("must not reach network") }
        assertTrue(runCatching { downloader.fetch(model, pin, dir, { error("metered") }, { _, _ -> }) }.isFailure)
        assertFalse(dir.resolve(pin.name + ".part").exists())
    }
}
