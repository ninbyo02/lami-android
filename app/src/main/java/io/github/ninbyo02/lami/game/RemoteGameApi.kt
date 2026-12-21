package io.github.ninbyo02.lami.game

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.ninbyo02.lami.util.normalizeServerBaseUrl
import io.github.ninbyo02.lami.util.isLoopbackServerHost
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Blocking transport. Call only from an I/O dispatcher; never retry mutations. */
internal class RemoteGameApi private constructor(
    private val endpoint: HttpUrl,
    private val token: String,
    private val client: OkHttpClient,
) : GameApi {
    private var session: String? = null
    private var closed = false

    companion object {
        fun connect(baseUrl: String, token: String): RemoteGameApi {
            require(token.matches(Regex("[A-Za-z0-9_-]{32,128}"))) { "Invalid gateway token" }
            val url = normalizeServerBaseUrl(baseUrl, authenticated = true)?.toHttpUrl()
                ?: throw IllegalArgumentException("Gateway requires HTTPS (HTTP only on loopback)")
            require(url.isHttps || isLoopbackServerHost(url.host)) { "Gateway requires HTTPS" }
            val endpoint = url.newBuilder().addPathSegments("v1/game").build()
            val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS).callTimeout(22, TimeUnit.SECONDS).build()
            val api = RemoteGameApi(endpoint, token, client)
            val result = api.rpc("connect").asJsonObject
            require(result.get("protocol").asInt == 1) { "Unsupported gateway protocol" }
            api.session = result.get("session").asString.also {
                require(it.matches(Regex("[a-f0-9-]{36}"))) { "Invalid session ID" }
            }
            return api
        }
    }

    @Synchronized private fun rpc(op: String, extras: JsonObject = JsonObject()): JsonElement {
        check(!closed) { "Gateway closed" }
        val body = extras.deepCopy().apply {
            addProperty("op", op)
            session?.let { addProperty("session", it) }
        }.toString()
        require(body.toByteArray(Charsets.UTF_8).size <= 8192) { "Gateway request too large" }
        val request = Request.Builder().url(endpoint).header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType())).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Gateway request rejected (HTTP ${response.code})")
            val source = response.body?.source() ?: throw IOException("Empty gateway response")
            if (source.request(65537)) throw IOException("Gateway response too large")
            val result = JsonParser.parseString(source.readUtf8()).asJsonObject.get("result")
                ?: throw IOException("Invalid gateway response")
            return result
        }
    }

    override fun getCapabilities(): JsonArray = rpc("getCapabilities").asJsonArray
    override fun observe(): JsonObject = rpc("observe").asJsonObject
    override fun execute(action: String, arguments: JsonObject): String {
        val id = UUID.randomUUID().toString()
        val result = rpc("execute", JsonObject().apply {
            addProperty("id", id); addProperty("action", action); add("arguments", arguments.deepCopy())
        }).asString
        check(result == id) { "Unexpected action ID; action outcome unknown" }
        return id
    }
    override fun getActionStatus(id: String): JsonObject? =
        rpc("getActionStatus", idArgs(id)).let { if (it.isJsonNull) null else it.asJsonObject }
    override fun getEvents(): JsonArray = rpc("getEvents").asJsonArray
    override fun cancel(id: String): Boolean = rpc("cancel", idArgs(id)).asBoolean
    private fun idArgs(id: String) = JsonObject().apply { addProperty("id", id) }

    @Synchronized override fun close() {
        if (closed) return
        try { if (session != null) rpc("close") } finally {
            closed = true
            session = null
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
