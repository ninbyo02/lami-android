package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.api.bearerToken
import io.github.ninbyo02.lami.api.serverHttpClient
import io.github.ninbyo02.lami.util.validateUrlFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject

internal const val CODEX_REGISTERED_PROVIDER_ROUTE = "registered_provider"

internal enum class CodexDevelopmentStatus(val userMessage: String) {
    ISOLATION_UNVERIFIED("PCに対応準備が確認できました。安全な実行環境の確認までサブスク開発は無効です。"),
    LEGACY_BRIDGE("PCブリッジが未対応です。従来のCodex接続はそのまま利用できます。"),
    CONNECTION_FAILED("PCブリッジの接続・認証を確認してください。"),
    PROTOCOL_UNSUPPORTED("対応していない接続仕様です。サブスク開発は開始しません。"),
}

/** v1 is deliberately capability-only; even a forged enabled flag cannot start a turn. */
internal fun parseCodexDevelopmentStatus(body: JSONObject): CodexDevelopmentStatus {
    if (body.opt("version") != 1) return CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED
    val routes = body.optJSONArray("routes") ?: return CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED
    val expected = mapOf(
        CODEX_REGISTERED_PROVIDER_ROUTE to ("existing" to true),
        "chatgpt_plan" to ("isolation_unverified" to false),
        "api_key" to ("not_implemented" to false),
    )
    if (routes.length() != expected.size) return CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED
    val seen = mutableSetOf<String>()
    for (i in 0 until routes.length()) {
        val route = routes.optJSONObject(i) ?: return CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED
        val id = route.opt("id") as? String ?: return CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED
        val contract = expected[id] ?: return CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED
        if (!seen.add(id) || route.opt("state") != contract.first ||
            route.opt("execution_enabled") != contract.second
        ) return CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED
    }
    return CodexDevelopmentStatus.ISOLATION_UNVERIFIED
}

private val developmentStatusClient = serverHttpClient(connectTimeoutMs = 2_000, readTimeoutMs = 3_000)
private const val MAX_CAPABILITY_BYTES = 16_384L

/** User-initiated GET to the configured PC only; no OAuth or inference request. */
internal suspend fun fetchCodexDevelopmentStatus(connection: StrataConnectionSettings): CodexDevelopmentStatus =
    withContext(Dispatchers.IO) {
        if (connection.apiKey.isEmpty() || connection.apiKey.any { it !in '!'..'~' } ||
            !validateUrlFormat(connection.baseUrl, authenticated = true).isValid
        ) return@withContext CodexDevelopmentStatus.CONNECTION_FAILED
        try {
            val config = RemoteProvider.CODEX.toOpenAiCompatibleConfig(connection.baseUrl, connection)
            if (config.defaultApiKey.isNullOrBlank()) return@withContext CodexDevelopmentStatus.CONNECTION_FAILED
            val request = Request.Builder().url(config.baseUrl + "development/capabilities")
                .bearerToken(config.defaultApiKey).build()
            developmentStatusClient.newCall(request).execute().use { response ->
                when (response.code) {
                    404 -> CodexDevelopmentStatus.LEGACY_BRIDGE
                    200 -> {
                        val source = response.body?.source()
                            ?: return@use CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED
                        if (source.request(MAX_CAPABILITY_BYTES + 1))
                            return@use CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED
                        val body = try { JSONObject(source.readUtf8()) } catch (_: Exception) {
                            return@use CodexDevelopmentStatus.PROTOCOL_UNSUPPORTED
                        }
                        parseCodexDevelopmentStatus(body)
                    }
                    else -> CodexDevelopmentStatus.CONNECTION_FAILED
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            CodexDevelopmentStatus.CONNECTION_FAILED
        }
    }
