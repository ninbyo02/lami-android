package io.github.ninbyo02.lami.spaces

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

internal class SpaceDataHttp(
    private val client: OkHttpClient,
    private val forbiddenIssue: SpaceConnectionIssue,
) {
    suspend fun get(
        url: HttpUrl,
        token: String,
        allowMissing: Boolean = false,
        headers: Map<String, String> = emptyMap(),
    ): JSONObject? =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            if (allowMissing && it.code == 404) return@use null
                            if (!it.isSuccessful) {
                                val issue = when (it.code) {
                                    401 -> SpaceConnectionIssue.SIGN_IN_REQUIRED
                                    403 -> forbiddenIssue
                                    else -> SpaceConnectionIssue.UNAVAILABLE
                                }
                                throw SpaceConnectionFailure(issue, it.code)
                            }
                            val source = it.body?.source() ?: throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
                            if (source.request(262_145L)) throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
                            JSONObject(source.readUtf8())
                        }
                    }
                    continuation.resumeWith(result)
                }
            })
        }

    companion object {
        val client: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}

private val mailControl = Regex("[\\p{Cc}]")

internal fun displayMailText(value: String) = value.replace(mailControl, " ").trim().take(512)
