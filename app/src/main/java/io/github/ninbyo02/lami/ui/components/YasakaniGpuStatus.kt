package io.github.ninbyo02.lami.ui.components

import io.github.ninbyo02.lami.api.ServerHttpClient
import io.github.ninbyo02.lami.api.bearerToken
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import io.github.ninbyo02.lami.viewmodels.parseConnectionUrl
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject

internal data class YasakaniGpuStatus(
    val usedBytes: Long,
    val totalBytes: Long,
    val contextLimit: Int,
    val activeContext: Int?,
    val automaticContext: Boolean,
)

private val yasakaniHealthClient = ServerHttpClient(
    OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS).build(),
)

internal suspend fun readYasakaniGpuStatus(
    baseUrl: String,
    settings: StrataConnectionSettings,
): YasakaniGpuStatus? = withContext(Dispatchers.IO) {
    try {
        val api = RemoteProvider.YASAKANI.toOpenAiCompatibleConfig(baseUrl, settings)
        val url = parseConnectionUrl(api.baseUrl)?.resolve("health") ?: return@withContext null
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .bearerToken(api.defaultApiKey).build()
        yasakaniHealthClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@withContext null
            parseYasakaniGpuStatus(JSONObject(response.peekBody(8_192).string()))
        }
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun parseYasakaniGpuStatus(data: JSONObject): YasakaniGpuStatus? {
    if (data.optString("component") != "yasakani-gpu-adapter") return null
    val memory = data.optJSONObject("gpu_memory") ?: return null
    val context = data.optJSONObject("context") ?: return null
    val total = memory.optLong("total_bytes", -1)
    val used = memory.optLong("used_bytes", -1)
    val limit = context.optInt("limit_tokens")
    if (total <= 0 || used !in 0..total || limit <= 0) return null
    return YasakaniGpuStatus(
        usedBytes = used,
        totalBytes = total,
        contextLimit = limit,
        activeContext = context.optInt("active_tokens").takeIf { it in 1..limit },
        automaticContext = context.optBoolean("automatic"),
    )
}
