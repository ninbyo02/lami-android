package io.github.ninbyo02.lami.viewmodels

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.json.JSONArray

internal enum class RemoteToolSupport { SUPPORTED, UNSUPPORTED, UNAVAILABLE }

internal enum class RemoteToolProbeFailure {
    TIMEOUT, NETWORK, SERVER_ERROR, INVALID_RESPONSE, MISSING_TOOL_CALL, MALFORMED_TOOL_CALL,
    RESULT_NOT_USED, INVALID_TARGET, EXPLICITLY_UNSUPPORTED,
}

internal data class RemoteToolProbeResult(
    val support: RemoteToolSupport,
    val failure: RemoteToolProbeFailure? = null,
    val httpCode: Int? = null,
)

private const val PROBE_FUNCTION = "lami_probe_lookup"
private const val MAX_RESPONSE_BYTES = 64 * 1024L
private val jsonMediaType = "application/json".toMediaType()
private val toolProbeClient = OkHttpClient.Builder()
    .callTimeout(120, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    // This probe only exchanges synthetic data. Recover stale pooled connections
    // without restarting the validated tool-call round trip.
    .retryOnConnectionFailure(true)
    .build()

internal fun remoteToolProbeUrl(
    provider: RemoteProvider, baseUrl: String, connection: StrataConnectionSettings = StrataConnectionSettings(),
): HttpUrl? {
    val input = baseUrl.trim().trimEnd('/')
    if (input.isEmpty()) return null
    val origin = (if ("://" in input) input else "http://$input").toHttpUrlOrNull() ?: return null
    if (origin.username.isNotEmpty() || origin.password.isNotEmpty() || origin.query != null || origin.fragment != null) {
        return null
    }
    return if (!provider.usesOpenAiCompatibleApi()) {
        val path = origin.encodedPath.trimEnd('/')
        val apiPath = if (path.endsWith("/api")) "$path/chat" else "$path/api/chat"
        origin.newBuilder().encodedPath(apiPath).build()
    } else {
        provider.toOpenAiCompatibleConfig(origin.toString(), connection).baseUrl.toHttpUrlOrNull()?.resolve("chat/completions")
    }
}

internal suspend fun probeRemoteToolSupport(
    provider: RemoteProvider,
    baseUrl: String,
    modelName: String,
    strata: StrataConnectionSettings = StrataConnectionSettings(),
): RemoteToolProbeResult {
    val url = remoteToolProbeUrl(provider, baseUrl, strata)
    if (url == null || modelName.isBlank()) return failedToolProbe(RemoteToolProbeFailure.INVALID_TARGET)
    val dialect = RemoteToolProbeDialect(provider)
    val apiKey = if (!provider.usesOpenAiCompatibleApi()) strata.apiKeyFor(baseUrl)
        else provider.toOpenAiCompatibleConfig(baseUrl, strata).defaultApiKey
    val challenge = RemoteToolProbeChallenge(freshProbeValue("ref"), freshProbeValue("result"))
    val messages = JSONArray().put(challenge.userMessage())
    val first = postRemoteToolProbe(url, apiKey, dialect.request(modelName, messages))
    first.failure?.let { return it }
    val assistant = dialect.assistantMessage(first.body)
        ?: return failedToolProbe(RemoteToolProbeFailure.INVALID_RESPONSE, first.code)
    val calls = assistant.optJSONArray("tool_calls")
    if (!assistant.isNull("tool_calls") && calls == null) {
        return failedToolProbe(RemoteToolProbeFailure.MALFORMED_TOOL_CALL, first.code)
    }
    if (calls == null || calls.length() == 0) {
        return failedToolProbe(RemoteToolProbeFailure.MISSING_TOOL_CALL, first.code)
    }
    val call = if (calls.length() == 1) dialect.validatedCall(calls.optJSONObject(0), challenge.reference) else null
    if (call == null) return failedToolProbe(RemoteToolProbeFailure.MALFORMED_TOOL_CALL, first.code)

    // The only tool result is synthetic. No registry, device or user data is consulted.
    messages.put(JSONObject().put("role", "assistant").put("content", "").put("tool_calls", JSONArray().put(call)))
    messages.put(dialect.toolResultMessage(call, challenge.marker))
    val second = postRemoteToolProbe(url, apiKey, dialect.request(modelName, messages, resolvingToolResult = true))
    second.failure?.let { return it }
    val final = dialect.assistantMessage(second.body)
        ?: return failedToolProbe(RemoteToolProbeFailure.INVALID_RESPONSE, second.code)
    val unexpectedCalls = !final.isNull("tool_calls") && final.optJSONArray("tool_calls")?.length() != 0
    val content = final.opt("content") as? String
    if (unexpectedCalls || content == null || !challenge.matches(content)) {
        return failedToolProbe(RemoteToolProbeFailure.RESULT_NOT_USED, second.code)
    }
    return RemoteToolProbeResult(RemoteToolSupport.SUPPORTED)
}

private fun freshProbeValue(prefix: String): String = "$prefix-${UUID.randomUUID().toString().take(12)}"

private data class RemoteToolProbeChallenge(val reference: String, val marker: String) {
    fun userMessage(): JSONObject = JSONObject().put("role", "user").put(
        "content",
        "Look up the verification code for reference $reference using $PROBE_FUNCTION. " +
            "Call it once with that exact reference. After you receive the result, reply with only the exact verification code.",
    )

    fun matches(answer: String): Boolean = Regex("(?<![A-Za-z0-9_-])${Regex.escape(marker)}(?![A-Za-z0-9_-])")
        .containsMatchIn(answer)
}

private class RemoteToolProbeDialect(private val provider: RemoteProvider) {
    private val isOllama = !provider.usesOpenAiCompatibleApi()

    fun request(model: String, messages: JSONArray, resolvingToolResult: Boolean = false): JSONObject {
        val function = JSONObject().put("name", PROBE_FUNCTION)
            .put("description", "Return the verification code for a synthetic test reference.")
            .put("parameters", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject().put("reference", JSONObject().put("type", "string")))
                .put("required", JSONArray().put("reference")))
        val tool = JSONObject().put("type", "function").put("function", function)
        return JSONObject().put("model", model).put("messages", messages).put("stream", false).apply {
                if (!isOllama || !resolvingToolResult) put("tools", JSONArray().put(tool))
                if (isOllama) {
                    put("options", JSONObject().put("temperature", 0).put("num_predict", 256))
                } else {
                    put("tool_choice", if (resolvingToolResult) "none" else "auto").put("max_tokens", 256)
                    if (provider == RemoteProvider.LEMONADE) {
                        put("temperature", 0)
                        put("cache_prompt", false)
                        put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
                    }
                }
            }
    }

    fun assistantMessage(body: JSONObject?): JSONObject? = if (isOllama) {
        body?.optJSONObject("message")
    } else {
        body?.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
    }

    fun validatedCall(call: JSONObject?, expectedReference: String): JSONObject? {
        if (call == null || (!isOllama && call.opt("type") != "function")) return null
        val function = call.optJSONObject("function") ?: return null
        if (function.opt("name") != PROBE_FUNCTION) return null
        val args = when (val raw = function.opt("arguments")) {
            is JSONObject -> raw.takeIf { isOllama }
            is String -> runCatching { JSONObject(raw) }.getOrNull()
            else -> null
        }
        if (args?.length() != 1 || args.opt("reference") != expectedReference) return null
        val validatedArgs = JSONObject().put("reference", expectedReference)
        val validatedFunction = JSONObject().put("name", PROBE_FUNCTION)
            .put("arguments", if (isOllama) validatedArgs else validatedArgs.toString())
        val validatedCall = JSONObject().put("type", "function").put("function", validatedFunction)
        if (isOllama) {
            validatedFunction.put("index", 0)
        } else {
            val id = (call.opt("id") as? String)?.takeIf { it.isNotBlank() && it.length <= 256 } ?: return null
            validatedCall.put("id", id)
        }
        return validatedCall
    }

    fun toolResultMessage(call: JSONObject, marker: String): JSONObject =
        JSONObject().put("role", "tool").put("content", JSONObject().put("code", marker).toString()).apply {
            if (isOllama) put("tool_name", PROBE_FUNCTION) else put("tool_call_id", call.getString("id"))
        }
}

private data class RemoteToolHttpResult(
    val body: JSONObject? = null,
    val code: Int? = null,
    val failure: RemoteToolProbeResult? = null,
)

private suspend fun postRemoteToolProbe(url: HttpUrl, apiKey: String?, payload: JSONObject): RemoteToolHttpResult =
    suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .apply { apiKey?.let { header("Authorization", "Bearer $it") } }
            .post(payload.toString().toRequestBody(jsonMediaType)).build()
        val call = toolProbeClient.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resume(RemoteToolHttpResult(failure = failedToolProbe(classifyToolProbeIOException(e))))
            }

            override fun onResponse(call: Call, response: Response) {
                val result = response.use {
                    val code = it.code
                    try {
                        val source = it.body?.source()
                        val json = if (source == null || source.request(MAX_RESPONSE_BYTES + 1)) null else {
                            val body = source.readUtf8()
                            runCatching { JSONObject(body) }.getOrNull()
                        }
                        val failure = when {
                            !it.isSuccessful -> classifyToolProbeHttpFailure(code, json)
                            json == null -> failedToolProbe(RemoteToolProbeFailure.INVALID_RESPONSE, code)
                            else -> null
                        }
                        RemoteToolHttpResult(json, code, failure)
                    } catch (error: IOException) {
                        RemoteToolHttpResult(code = code, failure = failedToolProbe(classifyToolProbeIOException(error), code))
                    }
                }
                continuation.resume(result)
            }
        })
    }

private fun classifyToolProbeIOException(error: IOException): RemoteToolProbeFailure =
    if (error is SocketTimeoutException || (error is InterruptedIOException && error.message == "timeout")) {
        RemoteToolProbeFailure.TIMEOUT
    } else {
        RemoteToolProbeFailure.NETWORK
    }

private fun classifyToolProbeHttpFailure(code: Int, body: JSONObject?): RemoteToolProbeResult {
    val error = body?.opt("error")
    val message = (when (error) {
        is JSONObject -> error.opt("message") as? String
        is String -> error
        else -> body?.opt("message") as? String
    }).orEmpty().lowercase()
    val explicitlyUnsupported = "does not support tools" in message ||
        "does not support tool calling" in message || "tool calling is not supported" in message ||
        "function calling is not supported" in message || "tools param requires --jinja" in message
    return if (code in setOf(400, 422, 500, 501) && explicitlyUnsupported) {
        RemoteToolProbeResult(RemoteToolSupport.UNSUPPORTED, RemoteToolProbeFailure.EXPLICITLY_UNSUPPORTED, code)
    } else {
        failedToolProbe(RemoteToolProbeFailure.SERVER_ERROR, code)
    }
}

private fun failedToolProbe(failure: RemoteToolProbeFailure, code: Int? = null) =
    RemoteToolProbeResult(RemoteToolSupport.UNAVAILABLE, failure, code)
