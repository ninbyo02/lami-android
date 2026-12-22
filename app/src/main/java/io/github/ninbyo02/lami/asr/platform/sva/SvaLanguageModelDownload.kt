package io.github.ninbyo02.lami.asr.platform.sva

import io.github.ninbyo02.lami.api.serverHttpClient
import io.github.ninbyo02.lami.util.serverUrlPolicyError
import java.io.File
import java.io.IOException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response

/** Fetch an explicitly selected source using the existing HTTP transport policy. */
internal object SvaLanguageModelDownload {
    private const val MAX_DOWNLOAD_BYTES = 256L * 1024 * 1024
    private val client by lazy { serverHttpClient(15_000L, 30_000L) }

    suspend fun fetch(cacheDirectory: File, address: String): ByteArray {
        var url = requireNotNull(address.trim().toHttpUrlOrNull()) { "Invalid language model URL" }
        repeat(6) {
            serverUrlPolicyError(url, authenticated = false)?.let { throw IOException(it) }
            when (val result = fetchOnce(cacheDirectory, url)) {
                is FetchResult.Model -> return result.bytes
                is FetchResult.Redirect -> url = result.url
            }
        }
        throw IOException("Too many download redirects")
    }

    private sealed interface FetchResult {
        data class Redirect(val url: HttpUrl) : FetchResult
        data class Model(val bytes: ByteArray) : FetchResult
    }

    private suspend fun fetchOnce(cacheDirectory: File, url: HttpUrl): FetchResult =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(Request.Builder().url(url).get().build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            if (it.code in setOf(301, 302, 303, 307, 308)) {
                                val next = it.header("Location")?.let(url::resolve)
                                    ?: throw IOException("Invalid download redirect")
                                if (url.isHttps && !next.isHttps) throw IOException("Insecure download redirect")
                                return@use FetchResult.Redirect(next)
                            }
                            if (!it.isSuccessful) throw IOException("Language model download failed (${it.code})")
                            val body = it.body ?: throw IOException("Empty model download")
                            if (body.contentLength() > MAX_DOWNLOAD_BYTES) throw IOException("Model download is too large")
                            val file = File.createTempFile("lami-udk-", ".download", cacheDirectory)
                            try {
                                body.byteStream().use { input ->
                                    file.outputStream().buffered().use { output ->
                                        val buffer = ByteArray(64 * 1024)
                                        var total = 0L
                                        while (continuation.isActive) {
                                            val count = input.read(buffer)
                                            if (count < 0) break
                                            total += count
                                            if (total > MAX_DOWNLOAD_BYTES) throw IOException("Model download is too large")
                                            output.write(buffer, 0, count)
                                        }
                                        if (!continuation.isActive) throw IOException("Model download cancelled")
                                    }
                                }
                                FetchResult.Model(SvaLanguageModelFile.read(file))
                            } finally { file.delete() }
                        }
                    }
                    if (continuation.isActive) continuation.resumeWith(result)
                    else (result.getOrNull() as? FetchResult.Model)?.bytes?.fill(0)
                }
            })
        }
}
