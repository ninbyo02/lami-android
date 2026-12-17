package io.github.ninbyo02.lami.mcp

import com.google.gson.JsonObject
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/** No logging, credential persistence, redirects, automatic replay or HTTP cache. */
internal class McpHttpTransport(private val endpoint: McpEndpoint, bearer: String) : McpTransport {
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()
    private val guard = Any()
    private var token: String? = bearer.trim().also {
        if ((endpoint.service.isGoogle && it.isEmpty()) || it.length > 8_192 ||
            it.any { ch -> ch.code !in 0x21..0x7e }) {
            throw McpFailure("有効なアクセストークンを確認してください。")
        }
    }

    override suspend fun post(message: JsonObject, requestId: Int?, version: String?, sessionId: String?): McpWireReply =
        suspendCancellableCoroutine { continuation ->
            synchronized(guard) {
                val credential = token
                if (credential == null) {
                    continuation.resumeWithException(McpFailure("接続は終了しました。"))
                    return@synchronized
                }
                val request = Request.Builder()
                    .url(endpoint.url)
                    .header("Accept", "application/json, text/event-stream")
                    .header("Cache-Control", "no-store")
                    .post(SingleDispatchBody(message.toString()))
                    .apply {
                        if (credential.isNotEmpty()) header("Authorization", "Bearer $credential")
                        version?.let { header("MCP-Protocol-Version", it) }
                        if (version == MCP_STATELESS_PROTOCOL) {
                            header("Mcp-Method", message.string("method") ?: throw McpFailure("MCP メソッドが不正です。"))
                            message.getAsJsonObject("params")?.string("name")?.let { header("Mcp-Name", it) }
                        }
                        sessionId?.let { header("Mcp-Session-Id", it) }
                    }.build()
                val call = http.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                if (!continuation.isActive) return@synchronized
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWithException(McpFailure("通信が完了しませんでした。実行結果が不明な場合があります。"))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching { response.use { decode(it, requestId) } }
                        continuation.resumeWith(result.fold(
                            onSuccess = { Result.success(it) },
                            onFailure = { Result.failure(if (it is McpFailure) it else McpFailure("MCP 応答を読み取れませんでした。")) },
                        ))
                    }
                })
            }
        }

    private fun decode(response: Response, requestId: Int?): McpWireReply {
        if (!response.isSuccessful) {
            throw McpFailure(when (response.code) {
                401, 403 -> "認証、アクセス権限、またはサービス側の承認が必要です。"
                429 -> "サービスの利用上限に達しました。"
                else -> "MCP サーバーが要求を完了しませんでした (HTTP ${response.code})。"
            })
        }
        val session = response.header("Mcp-Session-Id")
        if (requestId == null) {
            if (response.code != 202) throw McpFailure("初期化通知の応答が不正です。")
            return McpWireReply(null, session)
        }
        if (response.code != 200) throw McpFailure("MCP 応答の HTTP 状態が不正です。")
        val body = response.body ?: throw McpFailure("MCP 応答が空です。")
        val type = body.contentType()
        val result = when {
            type?.type == "application" && type.subtype == "json" ->
                decodeEnvelope(readBounded(body.byteStream()), requestId)
            type?.type == "text" && type.subtype == "event-stream" ->
                readMcpEventStream(body.byteStream(), requestId)
            else -> throw McpFailure("対応していない MCP 応答形式です。")
        } ?: throw McpFailure("要求に対応する MCP 応答がありません。")
        return McpWireReply(result, session)
    }

    override fun close() {
        synchronized(guard) {
            token = null
            http.dispatcher.cancelAll()
            http.connectionPool.evictAll()
        }
    }
}

/** A one-shot body prevents OkHttp follow-up/retry paths from replaying a tool call. */
private class SingleDispatchBody(json: String) : RequestBody() {
    private val bytes = json.toByteArray(Charsets.UTF_8)
    override fun contentType() = "application/json".toMediaType()
    override fun contentLength() = bytes.size.toLong()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
}

private const val MAX_REPLY_BYTES = 512 * 1024

private fun readBounded(input: InputStream): String {
    val bytes = input.readNBytes(MAX_REPLY_BYTES + 1)
    if (bytes.size > MAX_REPLY_BYTES) throw McpFailure("応答が上限を超えました。")
    return bytes.toString(Charsets.UTF_8)
}

/** Return null only for server notifications; server requests (including elicitation) fail closed. */
internal fun decodeEnvelope(text: String, requestId: Int): JsonObject? {
    val envelope = parseMcpJsonObject(text)
    if (envelope.string("jsonrpc") != "2.0") throw McpFailure("JSON-RPC バージョンが不正です。")
    if (envelope.has("method")) {
        if (envelope.has("id")) throw McpFailure("サーバーからの追加要求には未対応です。承認を回避して続行しません。")
        return null
    }
    val id = envelope.get("id")
    if (id == null || !id.isJsonPrimitive || !id.asJsonPrimitive.isNumber || id.asString != requestId.toString()) {
        throw McpFailure("要求 ID が一致しません。")
    }
    if (envelope.has("error")) throw McpFailure("MCP サーバーがエラーを返しました。")
    return envelope.getAsJsonObject("result") ?: throw McpFailure("MCP 実行結果がありません。")
}

/** Read only until the matching reply; cap total bytes even when the server never sends a newline. */
internal fun readMcpEventStream(input: InputStream, requestId: Int): JsonObject {
    val stream = BufferedInputStream(input)
    val line = ByteArrayOutputStream()
    val data = StringBuilder()
    var total = 0
    fun finishEvent(): JsonObject? {
        if (data.isEmpty()) return null
        val event = data.toString().removeSuffix("\n")
        data.setLength(0)
        return if (event.isBlank()) null else decodeEnvelope(event, requestId)
    }
    while (true) {
        val next = stream.read()
        if (next < 0) break // incomplete events must not be accepted as successful.
        if (++total > MAX_REPLY_BYTES) throw McpFailure("応答が上限を超えました。")
        if (next != '\n'.code) {
            line.write(next)
            continue
        }
        val value = line.toByteArray().toString(Charsets.UTF_8).removeSuffix("\r")
        line.reset()
        if (value.isEmpty()) {
            finishEvent()?.let { return it }
        } else if (value == "data" || value.startsWith("data:")) {
            data.append(value.removePrefix("data").removePrefix(":").removePrefix(" ")).append('\n')
        }
    }
    throw McpFailure("MCP ストリームが完了前に終了しました。")
}
