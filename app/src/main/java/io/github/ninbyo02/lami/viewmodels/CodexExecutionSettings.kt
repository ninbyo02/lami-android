package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.api.bearerToken
import io.github.ninbyo02.lami.api.serverHttpClient
import io.github.ninbyo02.lami.api.ssh.SshTunnels
import io.github.ninbyo02.lami.codex.CodexConversation
import io.github.ninbyo02.lami.util.validateUrlFormat
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

private val bridgeHealthClient = serverHttpClient(connectTimeoutMs = 2_000, readTimeoutMs = 3_000)

internal data class CodexExecutionSettings(
    val enabled: Boolean = false,
    val connection: StrataConnectionSettings = StrataConnectionSettings(),
) {
    val isConfigured: Boolean get() = connection.baseUrl.isNotBlank() && connection.apiKey.isNotBlank()
    fun isActive(provider: RemoteProvider): Boolean = enabled && provider.supportsCodexExecution()
}

internal fun prepareCodexRequest(
    request: JSONObject,
    provider: RemoteProvider,
    source: OpenAiCompatibleConfig,
    settings: CodexExecutionSettings,
    conversationId: String?,
): OpenAiCompatibleConfig {
    check(provider.supportsCodexExecution()) { "CodexでのPC作業はStrata・Lemonade・Ollama・OpenAI互換で使用できます。" }
    check(settings.isConfigured) { "設定画面でCodexのPC接続先と接続キーを登録してください。" }
    val validated = validateUrlFormat(settings.connection.baseUrl, authenticated = true)
    require(validated.isValid) { requireNotNull(validated.errorMessage) }
    val sourceUrl = SshTunnels.codexSourceUrl(settings.connection.baseUrl, provider, source.baseUrl)
    request.put("lami_codex", JSONObject().put("provider", provider.codexSourceName).put("base_url", sourceUrl)
        .put("billing_route", CODEX_REGISTERED_PROVIDER_ROUTE))
    if (!conversationId.isNullOrBlank()) request.put("user", conversationId)
    return RemoteProvider.CODEX.toOpenAiCompatibleConfig(settings.connection.baseUrl, settings.connection).also {
        check(!it.defaultApiKey.isNullOrBlank()) { "CodexのPC接続キーが接続先と一致しません。" }
    }
}

internal suspend fun attachLegacyCodexKeys(
    request: JSONObject,
    config: OpenAiCompatibleConfig,
    conversation: CodexConversation,
    threadSuffix: String,
) {
    val legacyChatKey = conversation.legacyChatKey ?: return
    val route = request.getJSONObject("lami_codex")
    val lookup = JSONObject().put("model", request.getString("model")).put("lami_codex", route)
    val requestBody = lookup.toString().toRequestBody("application/json".toMediaType())
    val preflight = Request.Builder().url(config.baseUrl + "conversation-migration")
        .bearerToken(config.defaultApiKey).post(requestBody).build()
    val migration = runInterruptible(Dispatchers.IO) {
        bridgeHealthClient.newCall(preflight).execute().use { response ->
            if (response.code == 404) return@use null
            if (!response.isSuccessful) {
                throw IOException("PCのCodex会話履歴を確認できませんでした（HTTP ${response.code}）。")
            }
            val body = response.body?.source() ?: throw IOException("PCのCodex会話履歴の応答が空です。")
            if (body.request(16_385)) throw IOException("PCのCodex会話履歴の応答が大きすぎます。")
            JSONObject(body.readUtf8())
        }
    } ?: return // Older bridges can still use the opaque ID for the new thread.
    route.put("legacy_chat_key", legacyChatKey)
    route.put("legacy_session_key", conversation.legacySessionKey(threadSuffix, migration.getString("session_key_suffix")))
    route.put("legacy_session_scope", migration.getString("session_key_scope"))
}

internal suspend fun validateCodexPcConnection(
    connection: StrataConnectionSettings,
    source: Pair<RemoteProvider, String>? = null,
): Boolean = registeredCodexPcSources(connection, listOfNotNull(source))?.let { source == null || source in it } == true

internal suspend fun registeredCodexPcSources(
    connection: StrataConnectionSettings,
    sources: List<Pair<RemoteProvider, String>>,
): Set<Pair<RemoteProvider, String>>? = withContext(Dispatchers.IO) {
    if (connection.apiKey.isEmpty() || connection.apiKey.any { it !in '!'..'~' } ||
        !validateUrlFormat(connection.baseUrl, authenticated = true).isValid
    ) return@withContext null
    val config = RemoteProvider.CODEX.toOpenAiCompatibleConfig(connection.baseUrl, connection)
    if (config.defaultApiKey.isNullOrBlank()) return@withContext null
    val request = Request.Builder().url(config.baseUrl.removeSuffix("v1/") + "health")
        .bearerToken(config.defaultApiKey).build()
    try {
        val health = bridgeHealthClient.newCall(request).execute().use { response ->
            if (response.code != 200) return@withContext null
            JSONObject(response.body?.string() ?: return@withContext null)
        }
        if (health.optJSONArray("sources")?.length()?.let { it > 0 } != true) return@withContext null
        val allowedUrls = health.optJSONObject("client_base_urls")
        sources.filterTo(mutableSetOf()) { (provider, url) ->
            val allowed = allowedUrls?.optJSONArray(provider.codexSourceName) ?: return@filterTo false
            val sourceUrl = runCatching { SshTunnels.codexSourceUrl(connection.baseUrl, provider, url) }
                .getOrNull() ?: return@filterTo false
            val requested = parseConnectionUrl(sourceUrl)?.toString()?.trimEnd('/') ?: return@filterTo false
            (0 until allowed.length()).any { index ->
                parseConnectionUrl(allowed.optString(index))?.toString()?.trimEnd('/') == requested
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}
