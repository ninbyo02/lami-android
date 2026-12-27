package io.github.ninbyo02.lami.ui.screens.settings

import androidx.room.withTransaction
import io.github.ninbyo02.lami.conversation.ConversationStyleSettings
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.api.ssh.SshTunnels
import io.github.ninbyo02.lami.api.ssh.isSshServerHost
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.dao.ServerConnection
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.entity.SelectedModel
import io.github.ninbyo02.lami.db.entity.ServerHost
import io.github.ninbyo02.lami.db.repository.BaseUrlRepository
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.util.normalizeServerBaseUrl
import io.github.ninbyo02.lami.util.validateUrlFormat
import io.github.ninbyo02.lami.viewmodels.CodexExecutionSettings
import io.github.ninbyo02.lami.viewmodels.RemoteModelRelease
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import io.github.ninbyo02.lami.viewmodels.parseConnectionUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl
import java.util.UUID

internal val serverInferencePresets = listOf(
    RemoteProvider.OLLAMA, RemoteProvider.LEMONADE, RemoteProvider.STRATA,
    RemoteProvider.YASAKANI, RemoteProvider.LM_STUDIO, RemoteProvider.VLLM, RemoteProvider.LAMI_TERMUX,
)
internal val serverServiceChoices = serverInferencePresets + RemoteProvider.OPENAI_COMPATIBLE

internal data class RemoteConnectionProfile(
    val provider: RemoteProvider,
    val connection: StrataConnectionSettings,
    val codex: CodexExecutionSettings,
    val unloadMode: LemonadeAutoUnloadMode,
    // Stable registered service identity; legacy endpoints fall back to canonical URL + provider.
    val conversationStyleScope: String? = null,
) {
    fun conversationStyleIdentity(url: String, model: String?) = ConversationStyleSettings.remoteIdentity(
        model, conversationStyleScope ?: "url:" + (parseConnectionUrl(url)?.toString()?.trimEnd('/') ?: url.trimEnd('/')) + ":" + provider.storageValue,
    )
}

internal data class LegacyServerSettings(
    val provider: RemoteProvider,
    val strata: StrataConnectionSettings,
    val openAi: StrataConnectionSettings,
    val codex: CodexExecutionSettings,
    val unloadMode: LemonadeAutoUnloadMode,
) {
    fun connectionFor(provider: RemoteProvider): StrataConnectionSettings = when (provider) {
        RemoteProvider.STRATA -> strata
        RemoteProvider.OPENAI_COMPATIBLE, RemoteProvider.YASAKANI -> openAi
        RemoteProvider.CODEX -> codex.connection
        else -> StrataConnectionSettings()
    }

    fun resolve(saved: ServerConnection?, fallback: RemoteProvider = provider): RemoteConnectionProfile {
        val endpoint = saved?.endpoint?.takeIf { it.provider != null }
            ?: return RemoteConnectionProfile(fallback, connectionFor(fallback), codex, unloadMode)
        val host = saved.host
        return RemoteConnectionProfile(
            provider = RemoteProvider.fromStorage(endpoint.provider),
            connection = StrataConnectionSettings(endpoint.url, endpoint.apiKey.orEmpty(), endpoint.exactApiPath),
            codex = CodexExecutionSettings(
                enabled = codex.enabled,
                connection = StrataConnectionSettings(host?.codexUrl.orEmpty(), host?.codexKey.orEmpty()),
            ),
            unloadMode = LemonadeAutoUnloadMode.fromStorage(endpoint.unloadMode ?: host?.unloadMode),
            conversationStyleScope = endpoint.hostId?.let { "profile:$it:${endpoint.id}:${endpoint.provider}" },
        )
    }
}

internal fun normalizeServerAddress(input: String): String =
    HttpUrl.Builder().scheme("http")
        .host(input.trim().removeSurrounding("[", "]")).build().host

internal fun defaultCodexBridgeUrl(address: String): String = serverServiceUrl(
    address, "https", requireNotNull(RemoteProvider.CODEX.defaultPort).toString(),
    RemoteProvider.CODEX.defaultApiPath,
)

internal fun serverServiceUrl(address: String, scheme: String, port: String, path: String): String {
    require(path.startsWith('/') && path.none { it == '?' || it == '#' || it == '\\' }) {
        "APIパスは / で始まるパスを指定してください"
    }
    val builder = HttpUrl.Builder().scheme(scheme).host(normalizeServerAddress(address)).encodedPath(path)
    if (port.isNotBlank()) {
        val portNumber = port.trim().toIntOrNull()
        require(portNumber != null && portNumber in 1..65535) { "ポートは1〜65535で指定してください" }
        builder.port(portNumber)
    }
    return checkedServerUrl(builder.build().toString().trimEnd('/'))
}

internal class ServerProfiles(private val db: AppDatabase) {
    private val endpoints = db.baseUrlDao()
    private val hosts = db.serverProfileDao()
    val groups = hosts.observeGroups()

    suspend fun importLegacy(legacy: LegacyServerSettings) = db.withTransaction {
        val saved = endpoints.getAll()
        val active = saved.singleOrNull { it.isActive }
        val legacyBridgeHost = parseConnectionUrl(legacy.codex.connection.baseUrl)?.host
        val existingHosts = hosts.hosts().associateBy { it.address }.toMutableMap()
        for (endpoint in saved.filter { it.hostId == null }) {
            val url = parseConnectionUrl(endpoint.url) ?: continue
            val address = url.host
            val host = existingHosts.getOrPut(address) {
                ServerHost(UUID.randomUUID().toString(), address, address, LemonadeAutoUnloadMode.OFF.storageValue)
            }
            val bridgeWasConfiguredForHost = endpoint.id == active?.id ||
                (active == null && host.address == legacyBridgeHost)
            val withCodex = if (bridgeWasConfiguredForHost && legacy.codex.isConfigured && host.codexUrl.isBlank()) {
                host.copy(codexUrl = legacy.codex.connection.baseUrl, codexKey = legacy.codex.connection.apiKey)
            } else {
                host
            }
            hosts.saveHost(withCodex)
            existingHosts[address] = withCodex
            val provider = when {
                endpoint.id == active?.id -> legacy.provider
                legacy.strata.matches(endpoint.url) -> RemoteProvider.STRATA
                legacy.openAi.matches(endpoint.url) -> RemoteProvider.OPENAI_COMPATIBLE
                url.port == RemoteProvider.OLLAMA.defaultPort -> RemoteProvider.OLLAMA
                url.port == RemoteProvider.LEMONADE.defaultPort -> RemoteProvider.LEMONADE
                url.port == 18080 -> RemoteProvider.STRATA
                url.port == RemoteProvider.LM_STUDIO.defaultPort -> RemoteProvider.LM_STUDIO
                else -> legacy.provider
            }
            val type = provider.takeUnless { it == RemoteProvider.CODEX } ?: RemoteProvider.OPENAI_COMPATIBLE
            endpoints.update(endpoint.copy(
                hostId = host.id,
                provider = type.storageValue,
                apiKey = legacy.connectionFor(type).takeIf { it.matches(endpoint.url) }?.apiKey,
                unloadMode = legacy.unloadMode.storageValue.takeIf { type == RemoteProvider.LEMONADE },
            ))
        }
    }

    suspend fun addHost(name: String, address: String, providers: Set<RemoteProvider>, scheme: String = "https") {
        val hostAddress = normalizeServerAddress(address)
        db.withTransaction {
            val host = ServerHost(
                UUID.randomUUID().toString(), name.trim().ifEmpty { hostAddress }, hostAddress,
                LemonadeAutoUnloadMode.OFF.storageValue,
            )
            require(hosts.hosts().none { it.address == hostAddress }) { "このアドレスは登録済みです" }
            hosts.saveHost(host)
            serverServiceChoices.filter(providers::contains).forEach { provider ->
                val url = serverServiceUrl(
                    hostAddress, scheme, provider.defaultPort?.toString().orEmpty(), provider.defaultApiPath,
                )
                endpoints.insert(BaseUrl(
                    url = url, hostId = host.id, provider = provider.storageValue,
                    exactApiPath = true,
                ))
            }
        }
        refreshConnection()
    }

    suspend fun recognizeLegacyYasakaniConnections() {
        for (group in groups.first()) {
            val bridge = StrataConnectionSettings(group.host.codexUrl, group.host.codexKey)
            if (bridge.baseUrl.isBlank() || bridge.apiKey.isBlank()) continue
            val candidates = group.connections.filter { endpoint ->
                endpoint.provider == RemoteProvider.OPENAI_COMPATIBLE.storageValue &&
                    parseConnectionUrl(endpoint.url)?.port == RemoteProvider.YASAKANI.defaultPort
            }
            for (endpoint in candidates) {
                val connection = StrataConnectionSettings(endpoint.url, endpoint.apiKey.orEmpty(), endpoint.exactApiPath)
                val verified = try {
                    RemoteModelRelease(RemoteProvider.YASAKANI, endpoint.url, connection, bridge)
                        .registeredYasakaniModel().isNotBlank()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (!verified) continue
                db.withTransaction {
                    val current = hosts.findConnection(endpoint.url) ?: return@withTransaction
                    val host = current.host ?: return@withTransaction
                    if (current.endpoint.id == endpoint.id && current.endpoint.provider == endpoint.provider &&
                        host.codexUrl == bridge.baseUrl && host.codexKey == bridge.apiKey
                    ) {
                        endpoints.update(current.endpoint.copy(provider = RemoteProvider.YASAKANI.storageValue))
                    }
                }
            }
        }
    }

    suspend fun saveHost(host: ServerHost) {
        val address = normalizeServerAddress(host.address)
        db.withTransaction {
            val current = hosts.hosts().single { it.id == host.id }
            require(!isSshServerHost(current.address) || address == current.address) {
                "SSH接続先を更新するにはPCのQRを読み直してください"
            }
            require(hosts.hosts().none { it.id != host.id && it.address == address }) { "このアドレスは登録済みです" }
            val codexUrl = parseConnectionUrl(host.codexUrl)
            val movedBridge = codexUrl?.takeIf { address != current.address && it.host == current.address }
                ?.newBuilder()?.host(address)?.build()?.toString()?.trimEnd('/')
            require(host.codexUrl.isBlank() || codexUrl != null) { "PC作業のURLを確認してください" }
            val bridgeUrl = (movedBridge ?: host.codexUrl.trim()).let {
                if (it.isEmpty()) it else checkedServerUrl(it, authenticated = host.codexKey.isNotBlank())
            }
            hosts.saveHost(host.copy(
                address = address, name = host.name.trim().ifEmpty { address },
                codexUrl = bridgeUrl, codexKey = validConnectionKey(host.codexKey),
            ))
            if (address != current.address) {
                endpoints.getAll().filter { it.hostId == host.id }.forEach { endpoint ->
                    val url = requireNotNull(parseConnectionUrl(endpoint.url)).newBuilder().host(address).build()
                    saveEndpointInTransaction(endpoint.copy(url = url.toString().trimEnd('/')))
                }
            }
        }
        refreshConnection()
    }

    suspend fun saveEndpoint(endpoint: BaseUrl) {
        db.withTransaction { saveEndpointInTransaction(endpoint) }
        refreshConnection()
    }

    suspend fun registerFromSetup(setup: ServerSetupRegistration, services: List<ServerSetupService>) {
        require(services.isNotEmpty() && services.all { it in setup.services })
        db.withTransaction {
            val host = hosts.hosts().firstOrNull { it.address == setup.address } ?: ServerHost(
                UUID.randomUUID().toString(), setup.name, setup.address, LemonadeAutoUnloadMode.OFF.storageValue,
            )
            val bridgeUrl = checkedServerUrl(setup.bridge.baseUrl, authenticated = setup.bridge.apiKey.isNotBlank())
            hosts.saveHost(host.copy(codexUrl = bridgeUrl, codexKey = validConnectionKey(setup.bridge.apiKey)))
            for (service in services) {
                val saved = hosts.findConnection(service.connection.baseUrl)?.endpoint
                val endpoint = saved ?: BaseUrl(url = service.connection.baseUrl)
                saveEndpointInTransaction(endpoint.copy(
                    url = service.connection.baseUrl, hostId = host.id, provider = service.provider.storageValue,
                    apiKey = service.connection.apiKey, exactApiPath = true,
                ))
            }
        }
        refreshConnection()
    }

    private suspend fun saveEndpointInTransaction(endpoint: BaseUrl) {
        val url = requireNotNull(parseConnectionUrl(endpoint.url)) { "接続URLを確認してください" }
        val host = hosts.hosts().single { it.id == endpoint.hostId }
        require(url.host == host.address) { "PCのアドレスと一致するURLを指定してください" }
        val canonical = checkedServerUrl(url.toString().trimEnd('/'), authenticated = !endpoint.apiKey.isNullOrBlank())
        val saved = endpoints.getAll()
        require(saved.none { it.id != endpoint.id && parseConnectionUrl(it.url)?.toString()?.trimEnd('/') == canonical }) {
            "この接続URLは登録済みです"
        }
        val previous = saved.firstOrNull { it.id == endpoint.id }
        val registered = endpoint.copy(
            url = canonical,
            label = endpoint.label?.trim()?.takeIf { it.isNotBlank() },
            apiKey = validConnectionKey(endpoint.apiKey.orEmpty()),
            isActive = previous?.isActive == true && normalizeServerBaseUrl(previous.url) == "$canonical/",
        )
        if (previous == null) {
            endpoints.insert(registered)
            return
        }

        endpoints.update(registered)
        val oldUrl = previous.url.trimEnd('/')
        if (oldUrl != canonical) {
            val models = db.modelPreferenceDao()
            models.getByBaseUrl(oldUrl)?.let { models.upsert(SelectedModel(canonical, it.modelName)) }
            models.deleteByBaseUrl(oldUrl)
        }
    }

    suspend fun selectEndpoint(confirmed: BaseUrl) {
        db.withTransaction {
            val current = endpoints.getAll().firstOrNull { it.id == confirmed.id }
            require(current != null && current.url == confirmed.url) {
                "接続先が変更されました。URLを確認して選び直してください"
            }
            checkedServerUrl(current.url, authenticated = !current.apiKey.isNullOrBlank())
            endpoints.setActive(confirmed.id)
        }
        refreshConnection()
    }

    suspend fun deleteEndpoint(id: Int) {
        endpoints.deleteById(id)
        refreshConnection()
    }

    suspend fun deleteHost(hostId: String) {
        val address = db.withTransaction {
            val saved = hosts.hosts().firstOrNull { it.id == hostId }
            hosts.deleteHost(hostId)
            saved?.address
        }
        if (address != null && isSshServerHost(address)) {
            withContext(Dispatchers.IO) { SshTunnels.remove(address) }
        }
        refreshConnection()
    }

    private suspend fun refreshConnection() {
        val repository = BaseUrlRepository(endpoints)
        val state = RetrofitClient.refreshBaseUrl(repository, ModelPreferenceRepository(db.modelPreferenceDao()))
        repository.updateActiveBaseUrl(state.baseUrl)
    }
}

private fun validConnectionKey(input: String): String = input.trim().also { key ->
    require(key.all { it in '!'..'~' }) { "接続キーに使用できない文字が含まれています" }
}

private fun checkedServerUrl(url: String, authenticated: Boolean = false): String {
    val validation = validateUrlFormat(url, authenticated)
    require(validation.isValid) { validation.errorMessage ?: "接続URLを確認してください" }
    return validation.normalizedUrl
}
