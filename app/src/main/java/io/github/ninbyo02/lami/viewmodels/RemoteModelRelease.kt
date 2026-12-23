package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.api.bearerToken
import io.github.ninbyo02.lami.api.serverHttpClient
import io.github.ninbyo02.lami.api.ssh.SshTunnels
import io.github.ninbyo02.lami.ui.screens.settings.LemonadeAutoUnloadMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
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

internal data class ReleaseState(
    val models: List<ReleasableModel>,
    val nativeStrata: Boolean = false,
    val sleeping: Boolean = false,
)

internal fun RemoteProvider.supportsManualRelease(): Boolean = this != RemoteProvider.CODEX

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
            RemoteProvider.OLLAMA, RemoteProvider.LAMI_TERMUX -> baseUrl
            RemoteProvider.STRATA, RemoteProvider.YASAKANI,
            RemoteProvider.VLLM, RemoteProvider.OPENAI_COMPATIBLE -> api.baseUrl.trimEnd('/').removeSuffix("/v1")
            else -> api.baseUrl
        },
    ))
    private val apiKey = connection.apiKeyFor(baseUrl) ?: api.defaultApiKey

    suspend fun models(): List<ReleasableModel> = readState().models

    suspend fun readState(): ReleaseState = withContext(Dispatchers.IO) {
        if (provider == RemoteProvider.YASAKANI) {
            val status = yasakani("status")
            val model = status.getString("model")
            val health = request(managementRoot.child("health"), apiKey)
            if (health.optString("model") != model) throw IOException("YASAKANIのロード状態を確認できませんでした")
            val models = if (health.getBoolean("loaded")) listOf(ReleasableModel(model)) else emptyList()
            // The bridge can queue the release even during a Codex turn.
            return@withContext ReleaseState(models)
        }
        if (provider == RemoteProvider.LM_STUDIO) return@withContext lmStudioState()
        if (provider == RemoteProvider.VLLM) return@withContext vllmState()
        if (provider == RemoteProvider.OPENAI_COMPATIBLE) return@withContext routerState()
        val (path, field) = when (provider) {
            RemoteProvider.OLLAMA, RemoteProvider.LAMI_TERMUX -> "api/ps" to "models"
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
        if (provider == RemoteProvider.LAMI_TERMUX && !response.optBoolean("supports_unload")) {
            throw IOException("モデル解放に対応したLAMI Gatewayに接続してください")
        }
        val rows = response.optJSONArray(field) ?: throw IOException("ロード状態を確認できませんでした")
        ReleaseState(buildList {
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val id = when (provider) {
                    RemoteProvider.OLLAMA, RemoteProvider.LAMI_TERMUX -> row.optString("name", row.optString("model"))
                    RemoteProvider.LEMONADE -> row.optString("model_name")
                    else -> row.optString("model", row.optString("id"))
                }.takeIf { it.isNotBlank() } ?: continue
                val busy = row.optBoolean("busy") || row.optBoolean("is_busy") || row.optBoolean("is_streaming") ||
                    row.optBoolean("pinned") || row.optString("state").lowercase() in setOf("starting", "stopping", "busy")
                add(ReleasableModel(id, busy, row.optLong("last_use", -1).takeIf { it >= 0 }))
            }
        })
    }

    private suspend fun routerState(): ReleaseState {
        val unsupported = "このOpenAI互換サーバーに対応するモデル解放APIが見つかりません"
        val response = try {
            request(managementRoot.child("models"), apiKey)
        } catch (error: HttpFailure) {
            if (error.status in listOf(404, 405)) throw IOException(unsupported, error)
            throw error
        }
        val rows = response.optJSONArray("data") ?: throw IOException(unsupported)
        return ReleaseState(buildList {
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                val status = row.optJSONObject("status")?.optString("value")?.takeIf { it.isNotBlank() }
                    ?: throw IOException(unsupported)
                if (status in setOf("loaded", "sleeping", "loading", "unloading", "stopping")) {
                    val id = row.getString("id")
                    if (id.isBlank()) throw IOException("モデルIDを確認できませんでした")
                    add(ReleasableModel(id, busy = status != "loaded" && status != "sleeping"))
                }
            }
        })
    }

    private suspend fun vllmSleeping(): Boolean = try {
        request(managementRoot.child("is_sleeping"), apiKey).getBoolean("is_sleeping")
    } catch (error: HttpFailure) {
        if (error.status in listOf(404, 405)) throw IOException("このvLLMサーバーではスリープAPIを利用できません", error)
        throw error
    }

    private suspend fun vllmState(): ReleaseState {
        if (vllmSleeping()) return ReleaseState(emptyList(), sleeping = true)
        val rows = request(requireNotNull(parseConnectionUrl(api.baseUrl)).child("models"), apiKey)
            .getJSONArray("data")
        val names = List(rows.length()) { rows.getJSONObject(it).getString("id") }.filter { it.isNotBlank() }
        val engine = names.distinct().sorted().joinToString(" / ").takeIf { it.isNotBlank() }
        return ReleaseState(listOfNotNull(engine?.let { ReleasableModel(it) }))
    }

    suspend fun wakeVllm(): Boolean {
        check(provider == RemoteProvider.VLLM)
        withContext(Dispatchers.IO) {
            if (vllmSleeping()) request(managementRoot.child("wake_up"), apiKey, JSONObject())
        }
        repeat(20) {
            if (!withContext(Dispatchers.IO) { vllmSleeping() }) return true
            delay(500)
        }
        return false
    }

    private suspend fun lmStudioState(): ReleaseState {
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

    private suspend fun nativeStrataState(): ReleaseState {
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
        allowRelease: suspend () -> Boolean = { true },
        onWaiting: () -> Unit = {},
    ): Boolean {
        require(model.isNotBlank())
        if (provider == RemoteProvider.YASAKANI) {
            if (models().none { it.id == model }) return true
            if (!allowRelease()) return false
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
        if (provider == RemoteProvider.VLLM && !state.sleeping && state.models.none { it.id == model }) {
            throw IOException("vLLMのモデル構成が変わりました。画面を開き直してください")
        }
        val loaded = state.models.firstOrNull { it.id == model } ?: return true
        if (expectedLastUse != null && loaded.lastUsed != expectedLastUse) return false
        check(!loaded.busy) { "モデルは使用中または固定されています" }
        if (!allowRelease()) return false
        withContext(Dispatchers.IO) {
            when (provider) {
                RemoteProvider.OLLAMA -> request(managementRoot.child("api/generate"), apiKey,
                    JSONObject().put("model", model).put("keep_alive", 0).put("stream", false))
                RemoteProvider.LAMI_TERMUX -> {
                    try {
                        request(managementRoot.child("api/unload"), apiKey, JSONObject().put("model", model))
                    } catch (error: HttpFailure) {
                        if (error.status in listOf(401, 403)) {
                            throw IOException("LAMI Gatewayのモデル管理キーを接続設定で確認してください", error)
                        }
                        if (error.status == 409) throw IOException("LAMI Gatewayの生成が終わってから解放してください", error)
                        throw error
                    }
                }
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
                RemoteProvider.VLLM -> request(
                    managementRoot.child("sleep").newBuilder()
                        .addQueryParameter("level", "1").addQueryParameter("mode", "wait").build(),
                    apiKey, JSONObject(),
                )
                RemoteProvider.OPENAI_COMPATIBLE -> request(managementRoot.child("models/unload"), apiKey,
                    JSONObject().put("model", model))
                else -> error("このサービスはモデル解放に対応していません")
            }
        }
        onWaiting()
        repeat(20) {
            val current = readState()
            if (if (provider == RemoteProvider.VLLM) current.sleeping else current.models.none { it.id == model }) {
                return true
            }
            delay(500)
        }
        return false
    }

    suspend fun registeredYasakaniModel(): String = withContext(Dispatchers.IO) {
        check(provider == RemoteProvider.YASAKANI)
        yasakani("status").getString("model")
    }

    private suspend fun yasakani(action: String, model: String? = null): JSONObject {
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

    private suspend fun request(
        url: HttpUrl,
        key: String?,
        body: JSONObject? = null,
        waitForRelease: Boolean = body != null,
    ): JSONObject {
        val request = Request.Builder().url(url).bearerToken(key).apply {
            body?.let { post(it.toString().encodeToByteArray().toRequestBody(jsonMediaType)) }
        }.build()
        val client = if (waitForRelease) modelReleaseClient else modelStatusClient
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching {
                        response.use {
                            if (!it.isSuccessful) throw HttpFailure(it.code)
                            val payload = it.body?.string().orEmpty()
                            if (payload.trimStart().startsWith('{')) JSONObject(payload) else JSONObject()
                        }
                    })
                }
            })
        }
    }
}
