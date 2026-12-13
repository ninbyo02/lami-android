package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/** Separate one-shot planner requests. The ordinary chat protocol/history is never changed. */
internal class RemoteControlChatHttpModel(
    private val baseUrl: String,
    private val provider: RemoteProvider,
    private val modelName: String,
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS).build(),
    private val strata: StrataConnectionSettings = StrataConnectionSettings(),
) : RemoteControlChatModel {
    private val client = if (provider.usesConnectionApiKey() || strata.apiKeyFor(baseUrl) != null) {
        client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    } else {
        client
    }

    override suspend fun generate(prompt: String): String = suspendCancellableCoroutine { continuation ->
        if (modelName.isBlank()) { continuation.resumeWithException(IOException("モデルを選択してください。")); return@suspendCancellableCoroutine }
        val compatible = provider.usesOpenAiCompatibleApi()
        val configuration = if (compatible) provider.toOpenAiCompatibleConfig(baseUrl, strata) else null
        val apiKey = if (configuration != null) configuration.defaultApiKey else strata.apiKeyFor(baseUrl)
        val endpoint = if (configuration != null) configuration.baseUrl + "chat/completions"
            else baseUrl.trimEnd('/') + "/api/generate"
        val body = if (compatible) JSONObject().put("model", modelName).put("stream", false)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
            .put("temperature", 0).put("max_tokens", 384)
        else JSONObject().put("model", modelName).put("prompt", prompt).put("stream", false)
            .put("options", JSONObject().put("temperature", 0).put("num_predict", 384))
        val request = try {
            Request.Builder().url(endpoint).post(body.toString().toRequestBody("application/json".toMediaType()))
                .apply { apiKey?.let { header("Authorization", "Bearer $it") } }.build()
        } catch (error: Exception) { continuation.resumeWithException(error); return@suspendCancellableCoroutine }
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
            override fun onResponse(call: Call, response: Response) {
                response.use {
                    try {
                        if (!response.isSuccessful) throw IOException("操作計画の取得に失敗しました（HTTP ${response.code}）。")
                        val reader = response.body?.charStream() ?: throw IOException("空の応答です。")
                        val text = StringBuilder()
                        val buffer = CharArray(1024)
                        while (true) {
                            val count = reader.read(buffer)
                            if (count < 0) break
                            text.append(buffer, 0, count)
                            require(text.length <= 32_768) { "応答が長すぎます。" }
                        }
                        val json = JSONObject(text.toString())
                        val value = if (compatible) json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").get("content") else json.get("response")
                        require(value is String && value.isNotBlank()) { "操作計画がありません。" }
                        if (continuation.isActive) continuation.resume(value)
                    } catch (error: Exception) { if (continuation.isActive) continuation.resumeWithException(error) }
                }
            }
        })
    }
}
