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
    check(provider.supportsCodexExecution()) { "CodexでのPC作業はStrata・Lemonade・Ollamaで使用できます。" }
    check(settings.isConfigured) { "設定画面でCodexのPC接続先と接続キーを登録してください。" }
    request.put("lami_codex", JSONObject().put("provider", provider.storageValue).put("base_url", source.baseUrl))
    if (!conversationId.isNullOrBlank()) request.put("user", conversationId)
    return RemoteProvider.CODEX.toOpenAiCompatibleConfig(settings.connection.baseUrl, settings.connection).also {
        check(!it.defaultApiKey.isNullOrBlank()) { "CodexのPC接続キーが接続先と一致しません。" }
    }
}

internal suspend fun validateCodexPcConnection(connection: StrataConnectionSettings): Boolean = withContext(Dispatchers.IO) {
    if (connection.apiKey.any { it !in '!'..'~' }) return@withContext false
    val config = RemoteProvider.CODEX.toOpenAiCompatibleConfig(connection.baseUrl, connection)
    if (config.defaultApiKey.isNullOrBlank()) return@withContext false
    val endpoint = URL(config.baseUrl.removeSuffix("v1/") + "health").openConnection() as HttpURLConnection
    try {
        endpoint.connectTimeout = 2_000
        endpoint.readTimeout = 3_000
        endpoint.instanceFollowRedirects = false
        endpoint.setRequestProperty("Authorization", "Bearer ${config.defaultApiKey}")
        endpoint.responseCode == 200 && endpoint.inputStream.bufferedReader().use {
            JSONObject(it.readText()).optJSONArray("sources")?.length()?.let { count -> count > 0 } == true
        }
    } catch (_: Exception) {
        false
    } finally {
        endpoint.disconnect()
    }
}
