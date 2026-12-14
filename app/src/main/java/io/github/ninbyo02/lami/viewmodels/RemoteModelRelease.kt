package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.api.bearerToken
import io.github.ninbyo02.lami.api.serverHttpClient
import io.github.ninbyo02.lami.api.ssh.SshTunnels
import io.github.ninbyo02.lami.ui.screens.settings.LemonadeAutoUnloadMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

private val modelStatusClient = serverHttpClient(connectTimeoutMs = 5_000, readTimeoutMs = 10_000)
private val modelReleaseClient = serverHttpClient(connectTimeoutMs = 5_000, readTimeoutMs = 130_000)
private val jsonMediaType = "application/json".toMediaType()

internal data class ReleasableModel(
    val id: String,
    val busy: Boolean = false,
    val lastUsed: Long? = null,
)

private data class ReleaseState(val models: List<ReleasableModel>, val nativeStrata: Boolean = false)

internal fun RemoteProvider.supportsManualRelease(): Boolean =
    this == RemoteProvider.OLLAMA || this == RemoteProvider.LEMONADE ||
        this == RemoteProvider.STRATA || this == RemoteProvider.YASAKANI || this == RemoteProvider.LM_STUDIO

internal fun RemoteProvider.supportsAutoRelease(): Boolean =
    this == RemoteProvider.OLLAMA || this == RemoteProvider.LEMONADE || this == RemoteProvider.LM_STUDIO

internal fun LemonadeAutoUnloadMode.ollamaKeepAlive(): String? =
    delayMs?.let { "${it / 1000}s" }

internal fun RemoteProvider.lmStudioIdleTtl(mode: LemonadeAutoUnloadMode): Long? =
    mode.delayMs?.takeIf { this == RemoteProvider.LM_STUDIO }?.let { (it / 1000).coerceAtLeast(1) }

internal class RemoteModelRelease(
    private val provider: RemoteProvider,
    baseUrl: String,
    connection: StrataConnectionSettings,
    private val bridge: StrataConnectionSettings = StrataConnectionSettings(),
) {
    private val api = provider.toOpenAiCompatibleConfig(baseUrl, connection)
    private val managementRoot = requireNotNull(parseConnectionUrl(
        when (provider) {
            RemoteProvider.OLLAMA -> baseUrl
            RemoteProvider.STRATA -> api.baseUrl.trimEnd('/').removeSuffix("/v1")
            else -> api.baseUrl
        },
    ))
    private val apiKey = connection.apiKeyFor(baseUrl) ?: api.defaultApiKey

    suspend fun models(): List<ReleasableModel> = readState().models

    private suspend fun readState(): ReleaseState = withContext(Dispatchers.IO) {
        if (provider == RemoteProvider.YASAKANI) {
            val status = yasakani("status")
            return@withContext ReleaseState(listOf(ReleasableModel(status.getString("model"))))
        }
        if (provider == RemoteProvider.LM_STUDIO) return@withContext lmStudioState()
        val (path, field) = when (provider) {
            RemoteProvider.OLLAMA -> "api/ps" to "models"
            RemoteProvider.LEMONADE -> "health" to "all_models_loaded"
            RemoteProvider.STRATA -> "running" to "running"
            else -> error("このサービスはモデル解放に対応していません")
        }
        val response = try {
            request(managementRoot.child(path), apiKey)
        } catch (error: HttpFailure) {
            if (provider == RemoteProvider.STRATA && error.status in listOf(404, 405)) {
                return@withContext nativeStrataState()
            }
            throw error
        }
        val rows = response.optJSONArray(field) ?: throw IOException("ロード状態を確認できませんでした")
        ReleaseState(buildList {
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val id = when (provider) {
                    RemoteProvider.OLLAMA -> row.optString("name", row.optString("model"))
                    RemoteProvider.LEMONADE -> row.optString("model_name")
                    else -> row.optString("model", row.optString("id"))
                }.takeIf { it.isNotBlank() } ?: continue
                val busy = row.optBoolean("is_busy") || row.optBoolean("is_streaming") ||
                    row.optBoolean("pinned") || row.optString("state").lowercase() in setOf("starting", "stopping", "busy")
                add(ReleasableModel(id, busy, row.optLong("last_use", -1).takeIf { it >= 0 }))
            }
        })
    }

    private fun lmStudioState(): ReleaseState {
        val response = try {
            request(lmStudioModelsUrl(), apiKey)
        } catch (error: HttpFailure) {
            if (error.status == 404 || error.status == 405) {
                throw IOException("LM Studio 0.4.0以降のモデル管理APIを確認してください", error)
            }
            throw error
        }
        val models = response.optJSONArray("models") ?: throw IOException("LM Studioのロード状態を確認できませんでした")
        return ReleaseState(buildList {
            for (index in 0 until models.length()) {
                val instances = models.getJSONObject(index).getJSONArray("loaded_instances")
                for (instanceIndex in 0 until instances.length()) {
                    val instance = instances.getJSONObject(instanceIndex)
                    val id = instance.getString("id")
                    require(id.isNotBlank()) { "LM StudioのモデルIDを確認できませんでした" }
                    add(ReleasableModel(id, busy = instance.optBoolean("is_busy") || instance.optBoolean("is_streaming")))
                }
            }
        })
    }

    private fun lmStudioModelsUrl(): HttpUrl = requireNotNull(lmStudioNativeModelsUrl(api.baseUrl))

    private fun nativeStrataState(): ReleaseState {
        val status = request(managementRoot.child("v1/status"), apiKey)
        val model = status.getString("model")
        check(status.optString("service") == "strata" && model.isNotBlank()) {
            "Strataのロード状態を確認できませんでした"
        }
        val models = if (status.getBoolean("loaded")) {
            listOf(ReleasableModel(model, busy = (status.optJSONObject("activity")?.optInt("in_flight") ?: 0) > 0))
        } else {
            emptyList()
        }
        return ReleaseState(models, nativeStrata = true)
    }

    suspend fun release(
        model: String,
        expectedLastUse: Long? = null,
        onWaiting: () -> Unit = {},
    ): Boolean {
        require(model.isNotBlank())
        if (provider == RemoteProvider.YASAKANI) {
            val queued = withContext(Dispatchers.IO) { yasakani("unload", model) }
            val id = queued.getString("id")
            onWaiting()
            repeat(120) {
                delay(1_000)
                val state = withContext(Dispatchers.IO) { yasakani("status", model) }
                check(state.optString("id") == id) { "解放要求の状態を確認できませんでした" }
                when (state.getString("status")) {
                    "unloaded" -> return true
                    "failed" -> throw IOException("PC側でモデル解放に失敗しました")
                }
            }
            return false
        }

        val state = readState()
        val loaded = state.models.firstOrNull { it.id == model } ?: return true
        if (expectedLastUse != null && loaded.lastUsed != expectedLastUse) return false
        check(!loaded.busy) { "モデルは使用中または固定されています" }
        withContext(Dispatchers.IO) {
            when (provider) {
                RemoteProvider.OLLAMA -> request(managementRoot.child("api/generate"), apiKey,
                    JSONObject().put("model", model).put("keep_alive", 0).put("stream", false))
                RemoteProvider.LEMONADE -> request(managementRoot.child("unload"), apiKey,
                    JSONObject().put("model_name", model))
                RemoteProvider.LM_STUDIO -> {
                    val route = lmStudioModelsUrl().newBuilder().addPathSegment("unload").build()
                    val result = request(route, apiKey, JSONObject().put("instance_id", model))
                    if (result.optString("instance_id") != model) throw IOException("解放したモデルIDを確認できませんでした")
                }
                RemoteProvider.STRATA -> {
                    if (state.nativeStrata) {
                        request(managementRoot.child("v1/unload"), apiKey, JSONObject().put("model", model))
                    } else {
                        val route = managementRoot.child("api/models/unload").newBuilder().addPathSegment(model).build()
                        request(route, apiKey, JSONObject())
                    }
                }
                else -> error("このサービスはモデル解放に対応していません")
            }
        }
        onWaiting()
        repeat(20) {
            if (models().none { it.id == model }) return true
            delay(500)
        }
        return false
    }

    private fun yasakani(action: String, model: String? = null): JSONObject {
        check(bridge.baseUrl.isNotBlank() && bridge.apiKey.isNotBlank()) { "このPCのCodexブリッジを設定してください" }
        val endpoint = RemoteProvider.CODEX.toOpenAiCompatibleConfig(bridge.baseUrl, bridge)
        val sourceUrl = SshTunnels.codexSourceUrl(bridge.baseUrl, provider, api.baseUrl)
        val payload = JSONObject().put("action", action).put("lami_codex", JSONObject()
            .put("provider", provider.codexSourceName).put("base_url", sourceUrl))
        model?.let { payload.put("model", it) }
        return request(
            requireNotNull(parseConnectionUrl(endpoint.baseUrl)).child("model-release"), endpoint.defaultApiKey, payload,
            waitForRelease = action != "status",
        )
    }

    private fun HttpUrl.child(path: String): HttpUrl =
        newBuilder().encodedPath(encodedPath.trimEnd('/') + "/" + path).build()

    private class HttpFailure(val status: Int) : IOException("サーバーの応答を確認してください（HTTP $status）")

    private fun request(
        url: HttpUrl,
        key: String?,
        body: JSONObject? = null,
        waitForRelease: Boolean = body != null,
    ): JSONObject {
        val request = Request.Builder().url(url).bearerToken(key).apply {
            body?.let { post(it.toString().encodeToByteArray().toRequestBody(jsonMediaType)) }
        }.build()
        val client = if (waitForRelease) modelReleaseClient else modelStatusClient
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HttpFailure(response.code)
            val payload = response.body?.string().orEmpty()
            if (payload.trimStart().startsWith('{')) JSONObject(payload) else JSONObject()
        }
    }
}
