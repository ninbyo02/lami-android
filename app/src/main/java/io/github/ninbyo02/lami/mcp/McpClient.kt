package io.github.ninbyo02.lami.mcp

import com.google.gson.JsonObject
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

internal data class McpTool(
    val name: String,
    val description: String,
    val inputSchema: String,
    val effect: McpEffect,
)

internal class McpApproval internal constructor(
    val tool: McpTool,
    val arguments: String,
    val destination: String,
    internal val deadline: Long,
)

internal data class McpWireReply(val result: JsonObject?, val sessionId: String? = null)

internal interface McpTransport : AutoCloseable {
    suspend fun post(message: JsonObject, requestId: Int?, version: String?, sessionId: String?): McpWireReply
}

/**
 * A foreground session. The catalogue, arguments, results, token and approval never enter
 * TaskRepository, chat history, or any model prompt. No automatic dispatch or retry.
 */
internal class McpClient(
    private val endpoint: McpEndpoint,
    private val transport: McpTransport,
    private val elapsedMs: () -> Long,
) : AutoCloseable {
    private val lock = Mutex()
    private val closed = AtomicBoolean(false)
    private val expiresAt = elapsedMs() + SESSION_MS
    private var nextId = 1
    private var version: String? = null
    private var sessionId: String? = null
    private var catalogue: Map<String, McpTool> = emptyMap()
    private var pending: McpApproval? = null
    private var connected = false

    private fun requireActive() {
        if (closed.get() || elapsedMs() >= expiresAt) {
            close()
            throw McpFailure("接続の有効期限が切れました。再接続してください。")
        }
    }

    suspend fun connect(): List<McpTool> = lock.withLock {
        requireActive()
        if (connected) throw McpFailure("接続済みです。")
        try {
            // Google uses stateless 2026 MCP with per-request metadata.
            // Other servers use the 2025 Streamable HTTP initialization protocol.
            if (!endpoint.stateless) {
                val initialized = call("initialize", JsonObject().apply {
                    addProperty("protocolVersion", PROTOCOL)
                    add("capabilities", JsonObject())
                    add("clientInfo", JsonObject().apply {
                        addProperty("name", "LAMI")
                        addProperty("version", "1.0")
                    })
                })
                val negotiated = initialized.string("protocolVersion")
                if (negotiated == null || negotiated !in SUPPORTED_PROTOCOLS || initialized.getAsJsonObject("capabilities")?.has("tools") != true) {
                    throw McpFailure("対応する MCP プロトコルまたはツール機能がありません。")
                }
                version = negotiated
                transport.post(message("notifications/initialized", null, null), null, version, sessionId)
            } else {
                version = MCP_STATELESS_PROTOCOL
            }
            val discovered = linkedMapOf<String, McpTool>()
            val seen = mutableSetOf<String>()
            val cursors = mutableSetOf<String>()
            var cursor: String? = null
            var pages = 0
            do {
                if (++pages > 8) throw McpFailure("ツール一覧のページ上限を超えました。")
                val result = call("tools/list", JsonObject().apply { cursor?.let { addProperty("cursor", it) } })
                val entries = result.getAsJsonArray("tools") ?: throw McpFailure("ツール一覧が不正です。")
                for (entry in entries) {
                    val tool = entry.takeIf { it.isJsonObject }?.asJsonObject ?: throw McpFailure("ツール定義が不正です。")
                    val name = tool.string("name") ?: throw McpFailure("ツール名がありません。")
                    if (!TOOL_NAME.matches(name) || !seen.add(name) || seen.size > 128) {
                        throw McpFailure("ツール名が不正、重複、または上限超過です。")
                    }
                    val effect = endpoint.service.effect(name) ?: continue
                    if (effect == McpEffect.WRITE && !endpoint.allowWrites) continue
                    val schema = tool.getAsJsonObject("inputSchema") ?: throw McpFailure("入力仕様がありません。")
                    val schemaText = schema.toString()
                    if (schemaText.length > 32_768) throw McpFailure("入力仕様が大きすぎます。")
                    discovered[name] = McpTool(name, tool.string("description").orEmpty().take(1_000), schemaText, effect)
                }
                cursor = result.string("nextCursor")
                if (cursor != null && (cursor.isEmpty() || cursor.length > 2_048 || !cursors.add(cursor))) {
                    throw McpFailure("一覧の続き位置が不正です。")
                }
            } while (cursor != null)
            requireActive()
            catalogue = discovered.toMap()
            connected = true
            catalogue.values.toList()
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    suspend fun prepare(toolName: String, rawArguments: String): McpApproval = lock.withLock {
        requireActive()
        val tool = catalogue[toolName]?.takeIf { connected } ?: throw McpFailure("接続済みのツールを選択してください。")
        val canonical = parseMcpObject(rawArguments).toString()
        McpApproval(tool, canonical, endpoint.url.toString(), minOf(expiresAt, elapsedMs() + APPROVAL_MS))
            .also { pending = it }
    }

    suspend fun reject(approval: McpApproval) = lock.withLock {
        if (pending === approval) pending = null
    }

    suspend fun execute(
        approval: McpApproval,
        reviewGoogle: suspend (McpGoogleReview) -> McpGoogleDecision = { McpGoogleDecision.CANCEL },
    ): JsonObject = lock.withLock {
        requireActive()
        if (!connected || pending !== approval || elapsedMs() >= approval.deadline ||
            catalogue[approval.tool.name] != approval.tool) {
            pending = null
            throw McpFailure("承認が無効または期限切れです。内容を再確認してください。")
        }
        pending = null // consume before dispatch; even an indeterminate outcome must not be retried automatically.
        try {
            val original = JsonObject().apply {
                addProperty("name", approval.tool.name)
                add("arguments", parseMcpObject(approval.arguments))
            }
            var result = call("tools/call", original)
            var rounds = 0
            while (result.string("resultType") == "input_required") {
                if (!endpoint.service.isGoogle || ++rounds > 3) {
                    throw McpFailure("追加承認の上限または対応範囲を超えました。")
                }
                val challenge = McpGoogleChallenge.parse(result)
                val decision = withTimeoutOrNull(minOf(APPROVAL_MS, expiresAt - elapsedMs()).coerceAtLeast(1L)) {
                    reviewGoogle(challenge.review)
                } ?: McpGoogleDecision.CANCEL
                requireActive()
                result = call("tools/call", challenge.resume(original, decision))
                if (decision != McpGoogleDecision.ALLOW_ONCE) {
                    if (result.string("resultType") == "input_required") {
                        throw McpFailure("Google 側の承認を拒否したため操作を終了しました。")
                    }
                    break
                }
            }
            if (result.has("inputRequests") || result.has("requestState") ||
                (result.has("resultType") && result.string("resultType") != "complete")) {
                throw McpFailure("未完了または対応していない MCP 応答です。")
            }
            requireActive()
            result
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    private suspend fun call(method: String, params: JsonObject): JsonObject {
        requireActive()
        val id = nextId++
        val payload = if (endpoint.stateless) params.deepCopy().apply { add("_meta", mcpStatelessMeta(endpoint.service.isGoogle)) } else params
        val reply = transport.post(message(method, id, payload), id, version, sessionId)
        requireActive()
        val received = reply.sessionId
        if (received != null) {
            if (received.length !in 1..256 || received.any { it.code !in 0x21..0x7e } ||
                (method != "initialize" && received != sessionId)) {
                throw McpFailure("MCP セッションが不正です。")
            }
            sessionId = received
        }
        return reply.result ?: throw McpFailure("MCP 応答がありません。")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        transport.close()
        catalogue = emptyMap()
        pending = null
        sessionId = null
        // UI drops the client; any concurrent operation also checks closed.
    }

    companion object {
        const val SESSION_MS = 15 * 60 * 1000L
        const val APPROVAL_MS = 60 * 1000L
        private const val PROTOCOL = "2025-11-25"
        private val SUPPORTED_PROTOCOLS = setOf(PROTOCOL, "2025-06-18", "2025-03-26")
        private val TOOL_NAME = Regex("[A-Za-z0-9_.-]{1,128}")
        private fun message(method: String, id: Int?, params: JsonObject?) = JsonObject().apply {
            addProperty("jsonrpc", "2.0")
            addProperty("method", method)
            id?.let { addProperty("id", it) }
            params?.let { add("params", it) }
        }
    }
}

internal fun JsonObject.string(key: String): String? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
