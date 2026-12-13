package io.github.ninbyo02.lami.viewmodels

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    request.put("lami_codex", JSONObject().put("provider", provider.codexSourceName).put("base_url", source.baseUrl))
    if (!conversationId.isNullOrBlank()) request.put("user", conversationId)
    return RemoteProvider.CODEX.toOpenAiCompatibleConfig(settings.connection.baseUrl, settings.connection).also {
        check(!it.defaultApiKey.isNullOrBlank()) { "CodexのPC接続キーが接続先と一致しません。" }
    }
}

internal suspend fun validateCodexPcConnection(
    connection: StrataConnectionSettings,
    source: Pair<RemoteProvider, String>? = null,
): Boolean = registeredCodexPcSources(connection, listOfNotNull(source))?.let { source == null || source in it } == true

internal suspend fun registeredCodexPcSources(
    connection: StrataConnectionSettings,
    sources: List<Pair<RemoteProvider, String>>,
): Set<Pair<RemoteProvider, String>>? = withContext(Dispatchers.IO) {
    if (connection.apiKey.any { it !in '!'..'~' }) return@withContext null
    val config = RemoteProvider.CODEX.toOpenAiCompatibleConfig(connection.baseUrl, connection)
    if (config.defaultApiKey.isNullOrBlank()) return@withContext null
    val endpoint = URL(config.baseUrl.removeSuffix("v1/") + "health").openConnection() as HttpURLConnection
    try {
        endpoint.connectTimeout = 2_000
        endpoint.readTimeout = 3_000
        endpoint.instanceFollowRedirects = false
        endpoint.setRequestProperty("Authorization", "Bearer ${config.defaultApiKey}")
        if (endpoint.responseCode != 200) return@withContext null
        val health = endpoint.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        if (health.optJSONArray("sources")?.length()?.let { it > 0 } != true) return@withContext null
        val allowedUrls = health.optJSONObject("client_base_urls")
        sources.filterTo(mutableSetOf()) { (provider, url) ->
            val allowed = allowedUrls?.optJSONArray(provider.codexSourceName) ?: return@filterTo false
            val requested = parseConnectionUrl(url)?.toString()?.trimEnd('/') ?: return@filterTo false
            (0 until allowed.length()).any { index ->
                parseConnectionUrl(allowed.optString(index))?.toString()?.trimEnd('/') == requested
            }
        }
    } catch (_: Exception) {
        null
    } finally {
        endpoint.disconnect()
    }
}
