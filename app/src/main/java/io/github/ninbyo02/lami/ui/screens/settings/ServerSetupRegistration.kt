package io.github.ninbyo02.lami.ui.screens.settings

import io.github.ninbyo02.lami.api.ssh.SshEndpoint
import io.github.ninbyo02.lami.api.ssh.SshPairing
import io.github.ninbyo02.lami.api.ssh.SshTunnels
import io.github.ninbyo02.lami.util.validateUrlFormat
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import io.github.ninbyo02.lami.viewmodels.fetchAvailableModelsFromServer
import io.github.ninbyo02.lami.viewmodels.parseConnectionUrl
import io.github.ninbyo02.lami.viewmodels.registeredCodexPcSources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import org.json.JSONException
import org.json.JSONObject

internal data class ServerSetupRegistration(
    val name: String,
    val address: String,
    val bridge: StrataConnectionSettings,
    val services: List<ServerSetupService>,
)

internal data class ServerSetupService(
    val provider: RemoteProvider,
    val connection: StrataConnectionSettings,
)

internal suspend fun registerSshSetup(pairing: SshPairing): ServerSetupRegistration =
    runInterruptible(Dispatchers.IO) {
        val services = SshTunnels.register(pairing)
        ServerSetupRegistration(
            name = pairing.name,
            address = pairing.pc.host,
            bridge = services.bridge.connection(),
            services = services.inference.map { ServerSetupService(it.provider, it.connection()) },
        )
    }

private fun SshEndpoint.connection(): StrataConnectionSettings =
    StrataConnectionSettings(url.toString().trimEnd('/'), apiKey, exactApiPath = true)

internal fun parseServerSetupQr(text: String): ServerSetupRegistration? = try {
    readServerSetupQr(JSONObject(text))
} catch (_: JSONException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private fun readServerSetupQr(json: JSONObject): ServerSetupRegistration {
    require(json.optString("type") == "lami-pc-setup" && json.opt("version") == 1)
    val token = json.getString("token")
    require(token.length >= 32 && token.all { it in '!'..'~' })
    val bridge = readSetupUrl(json.getString("bridge"), authenticated = true)
    require(bridge.encodedPath.trimEnd('/') == "/v1")
    val entries = json.getJSONArray("services")
    val services = List(entries.length()) { index ->
        val entry = entries.getJSONObject(index)
        val provider = RemoteProvider.entries.firstOrNull { it.storageValue == entry.getString("provider") }
        require(provider != null && (provider.supportsCodexExecution() || provider == RemoteProvider.VLLM ||
            provider == RemoteProvider.LM_STUDIO))
        val key = entry.optString("key", "")
        require(key.all { it in '!'..'~' })
        val url = readSetupUrl(entry.getString("url"), authenticated = key.isNotBlank())
        require(url.host == bridge.host && url != bridge)
        ServerSetupService(provider, StrataConnectionSettings(url.toString().trimEnd('/'), key, exactApiPath = true))
    }
    require(services.isNotEmpty() && services.distinctBy { it.connection.baseUrl }.size == services.size)
    return ServerSetupRegistration(
        name = json.optString("name").trim().ifBlank { bridge.host },
        address = bridge.host,
        bridge = StrataConnectionSettings(bridge.toString().trimEnd('/'), token, exactApiPath = true),
        services = services,
    )
}

private fun readSetupUrl(raw: String, authenticated: Boolean): HttpUrl {
    val validated = validateUrlFormat(raw, authenticated)
    require(validated.isValid)
    return requireNotNull(parseConnectionUrl(validated.normalizedUrl))
}

internal suspend fun verifyServerSetupServices(
    setup: ServerSetupRegistration,
    selected: List<ServerSetupService>,
): List<ServerSetupService> = withContext(Dispatchers.IO) {
    val codexSources = selected.filter { it.provider.supportsCodexExecution() }
        .map { it.provider to it.connection.baseUrl }
    val registered = requireNotNull(registeredCodexPcSources(setup.bridge, codexSources)) {
        "PCのCodexブリッジに接続できません。PC側のセットアップを確認してください。"
    }
    selected.filter { !it.provider.supportsCodexExecution() || (it.provider to it.connection.baseUrl) in registered }
        .map { service ->
            async {
                try {
                    fetchAvailableModelsFromServer(service.connection.baseUrl, service.provider, service.connection)
                    service
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
        }.awaitAll().filterNotNull()
}
