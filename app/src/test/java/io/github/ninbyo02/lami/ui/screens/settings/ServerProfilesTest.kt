package io.github.ninbyo02.lami.ui.screens.settings

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.entity.SelectedModel
import io.github.ninbyo02.lami.viewmodels.CodexExecutionSettings
import io.github.ninbyo02.lami.viewmodels.LocalStreamingChatServer
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import io.github.ninbyo02.lami.viewmodels.fetchAvailableModelsFromServer
import io.github.ninbyo02.lami.viewmodels.validateCodexPcConnection
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ServerProfilesTest {
    @Test
    fun qrImportsMultipleBackendsAndRepeatedRegistrationKeepsExistingServices() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java).build()
        val profiles = ServerProfiles(db)
        val token = "registration-test-token".repeat(3)
        val text = """{
            "type":"lami-pc-setup", "version":1, "name":"Work PC",
            "bridge":"https://192.168.1.50:18081/v1", "token":"$token",
            "services":[{"provider":"lemonade","url":"http://192.168.1.50:13305/api/v1"},
                         {"provider":"ollama","url":"http://192.168.1.50:11434"},
                         {"provider":"lm_studio","url":"http://192.168.1.50:1234/v1"},
                         {"provider":"vllm","url":"http://192.168.1.50:8000/v1"}]
        }""".trimIndent()
        val setup = requireNotNull(parseServerSetupQr(text))
        try {
            val ollama = setup.services[1]
            profiles.registerFromSetup(setup, listOf(ollama))
            val first = profiles.groups.first().single()
            assertEquals("Work PC", first.host.name)
            assertEquals(token, first.host.codexKey)
            assertEquals("ollama", first.connections.single().provider)
            assertNull(db.baseUrlDao().getActive())
            profiles.selectEndpoint(first.connections.single())
            assertEquals(ollama.connection.baseUrl, db.baseUrlDao().getActive()?.url)

            val lemonade = setup.services[0]
            profiles.registerFromSetup(setup, setup.services)
            profiles.registerFromSetup(setup, setup.services)
            val updated = profiles.groups.first().single()
            assertEquals(first.host.id, updated.host.id)
            assertEquals(setOf("lemonade", "ollama", "lm_studio", "vllm"), updated.connections.map { it.provider }.toSet())
            assertEquals(4, updated.connections.size)
            assertEquals(first.connections.single().id, updated.connections.single { it.provider == "ollama" }.id)
            assertEquals(ollama.connection.baseUrl, db.baseUrlDao().getActive()?.url)
            profiles.registerFromSetup(setup, listOf(lemonade))
            assertEquals(ollama.connection.baseUrl, db.baseUrlDao().getActive()?.url)
            assertNull(parseServerSetupQr(text.replace("192.168.1.50:11434", "192.168.1.51:11434")))
            assertNull(parseServerSetupQr(text.replace("https://192.168.1.50:18081", "http://192.168.1.50:18081")))
        } finally {
            db.close()
        }
    }

    @Test
    fun qrVerificationReturnsReachableBackendsWithoutRequiringCodexSupportForChatServers() = runBlocking {
        val replyWithModels = JSONObject().put("data", JSONArray().put(JSONObject().put("id", "fixture")))
        LocalStreamingChatServer(management = { _, _, _ -> 200 to replyWithModels }).use { lmStudio ->
            LocalStreamingChatServer(management = { _, _, _ -> 503 to JSONObject() }).use { vllm ->
                LocalStreamingChatServer(management = { _, _, _ ->
                    200 to JSONObject().put("sources", JSONArray(listOf("ollama")))
                        .put("client_base_urls", JSONObject())
                }).use { bridge ->
                    fun service(provider: RemoteProvider, url: String) =
                        ServerSetupService(provider, StrataConnectionSettings(url, exactApiPath = true))
                    val lm = service(RemoteProvider.LM_STUDIO, "${lmStudio.url}/v1")
                    val unreachable = service(RemoteProvider.VLLM, "${vllm.url}/v1")
                    val unregistered = service(RemoteProvider.OLLAMA, lmStudio.url)
                    val services = listOf(lm, unreachable, unregistered)
                    val setup = ServerSetupRegistration("PC", "127.0.0.1",
                        StrataConnectionSettings("${bridge.url}/v1", "bridge-fixture"), services)
                    assertEquals(listOf(lm), verifyServerSetupServices(setup, services))
                }
            }
        }
    }

    @Test
    fun qrHealthCheckRequiresTheSelectedUrlInTheBridgeAllowlist() = runBlocking {
        val url = "http://192.168.1.50:11434"
        LocalStreamingChatServer(management = { line, headers, _ ->
            if (line.startsWith("GET /health ") && headers.contains("Bearer bridge-fixture")) {
                200 to JSONObject().put("sources", JSONArray(listOf("ollama")))
                    .put("client_base_urls", JSONObject().put("ollama", JSONArray(listOf(url))))
            } else 401 to JSONObject()
        }).use { bridge ->
            val connection = StrataConnectionSettings("${bridge.url}/v1", "bridge-fixture")
            assertEquals(true, validateCodexPcConnection(connection, RemoteProvider.OLLAMA to "$url/"))
            assertEquals(false, validateCodexPcConnection(connection, RemoteProvider.OLLAMA to "$url/v1"))
            assertEquals(false, validateCodexPcConnection(connection, RemoteProvider.LEMONADE to url))
        }
    }

    @Test
    fun presetsRegisterInDisplayOrderWithTheTermuxGatewayPort() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java).build()
        try {
            val profiles = ServerProfiles(db)
            profiles.addHost("PC", "192.168.52.99", serverInferencePresets.reversed().toSet())
            val group = profiles.groups.first().single()
            assertEquals("", group.host.codexUrl)
            assertEquals("https://192.168.52.99:18081/v1", defaultCodexBridgeUrl(group.host.address))
            assertEquals(listOf("ollama", "lemonade", "strata", "yasakani", "lm_studio", "vllm", "lami_termux"),
                group.connections.sortedBy { it.id }.map { it.provider })
            assertEquals("https://192.168.52.99:8000/v1", group.connections.single { it.provider == "vllm" }.url)
            assertEquals("https://192.168.52.99:13511", group.connections.single { it.provider == "lami_termux" }.url)
            assertNull(db.baseUrlDao().getActive())
        } finally {
            db.close()
        }
    }

    @Test
    fun ollamaDiscoversModelsThroughTagsUnderBasePath() {
        val tagsResponse = JSONObject(
            """
            {
                "models": [
                    {"name": "qwen3:4b", "model": "qwen3:4b", "size": 2500000000},
                    {"name": "gemma3:4b", "model": "gemma3:4b", "size": 3300000000}
                ]
            }
            """.trimIndent()
        )
        LocalStreamingChatServer(management = { line, _, _ ->
            if (line.startsWith("GET /proxy/ollama/api/tags ")) {
                200 to tagsResponse
            } else {
                404 to JSONObject()
            }
        }).use { server ->
            val models = fetchAvailableModelsFromServer("${server.url}/proxy/ollama/", RemoteProvider.OLLAMA)
            assertEquals(listOf("qwen3:4b", "gemma3:4b"), models.map { it.name })
        }
    }

    @Test
    fun termuxGatewayDiscoversModelsThroughOllamaTags() {
        LocalStreamingChatServer(management = { line, _, _ ->
            if (line.startsWith("GET /api/tags ")) {
                200 to JSONObject().put("models", JSONArray().put(JSONObject().put("name", "lami:latest")))
            } else {
                404 to JSONObject()
            }
        }).use { server ->
            val models = fetchAvailableModelsFromServer(server.url, RemoteProvider.LAMI_TERMUX)
            assertEquals(listOf("lami:latest"), models.map { it.name })
        }
    }

    @Test
    fun existingYasakaniUsesTheTypedNameOnlyAfterTheBridgeConfirmsTheSource() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java).build()
        val yasakaniUrl = "https://192.168.52.99:8765/v1"
        LocalStreamingChatServer(management = { line, headers, body ->
            val payload = JSONObject(body)
            val source = payload.getJSONObject("lami_codex")
            if (line.startsWith("POST /v1/model-release ") && headers.contains("Bearer test-bridge") &&
                payload.optString("action") == "status" && source.optString("provider") == "openai_compatible" &&
                source.optString("base_url").trimEnd('/') == yasakaniUrl
            ) {
                200 to JSONObject().put("model", "model-a").put("status", "idle")
            } else {
                403 to JSONObject()
            }
        }).use { bridge ->
            try {
                val profiles = ServerProfiles(db)
                profiles.addHost("PC", "192.168.52.99", emptySet())
                val host = profiles.groups.first().single().host
                profiles.saveHost(host.copy(codexUrl = "${bridge.url}/v1", codexKey = "test-bridge"))
                val original = BaseUrl(url = yasakaniUrl, hostId = host.id, provider = "openai_compatible",
                    apiKey = "service-fixture", exactApiPath = true)
                profiles.saveEndpoint(original)
                val customUrl = "https://192.168.52.99:8765/other/v1"
                profiles.saveEndpoint(original.copy(url = customUrl))
                db.modelPreferenceDao().upsert(SelectedModel(yasakaniUrl, "model-a"))
                val confirmed = requireNotNull(db.serverProfileDao().findConnection(yasakaniUrl))
                profiles.selectEndpoint(confirmed.endpoint)
                profiles.recognizeLegacyYasakaniConnections()
                val active = requireNotNull(db.baseUrlDao().getActive())
                assertEquals("yasakani", active.provider)
                assertEquals(yasakaniUrl, active.url)
                assertEquals("service-fixture", active.apiKey)
                assertEquals("model-a", db.modelPreferenceDao().getByBaseUrl(yasakaniUrl)?.modelName)
                assertEquals("openai_compatible", db.serverProfileDao().findConnection(customUrl)?.endpoint?.provider)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun migrationPreservesActiveEndpointAndGroupsTheSamePc() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "server-profiles-migration-test"
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        context.deleteDatabase(name)
        val strata = "http://192.168.52.99:18080/v1"
        SQLiteDatabase.openOrCreateDatabase(path, null).use { old ->
            old.execSQL("CREATE TABLE base_url (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, url TEXT NOT NULL, isActive INTEGER NOT NULL)")
            old.execSQL("CREATE TABLE selected_model (baseUrl TEXT NOT NULL PRIMARY KEY, modelName TEXT NOT NULL)")
            old.execSQL("INSERT INTO base_url VALUES (10, ?, 1)", arrayOf<Any>(strata))
            old.execSQL("INSERT INTO base_url VALUES (11, 'http://192.168.52.99:11434', 0)")
            old.execSQL("INSERT INTO selected_model VALUES (?, 'my-strata-model')", arrayOf<Any>(strata))
            old.version = 3
        }
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_3_4).build()
        try {
            val bridge = StrataConnectionSettings("http://192.168.52.99:18081/v1", "test-bridge")
            val legacy = LegacyServerSettings(
                RemoteProvider.STRATA, StrataConnectionSettings(strata, "test-strata"),
                StrataConnectionSettings(), CodexExecutionSettings(true, bridge), LemonadeAutoUnloadMode.OFF,
            )
            val profiles = ServerProfiles(db)
            profiles.importLegacy(legacy)
            profiles.importLegacy(legacy)
            val group = profiles.groups.first().single()
            assertEquals(setOf(10, 11), group.connections.map { it.id }.toSet())
            assertEquals(setOf("strata", "ollama"), group.connections.map { it.provider }.toSet())
            assertEquals(10, db.baseUrlDao().getActive()?.id)
            assertEquals("my-strata-model", db.modelPreferenceDao().getByBaseUrl(strata)?.modelName)
            val active = legacy.resolve(db.serverProfileDao().observeActive().first())
            assertEquals("test-strata", active.connection.apiKey)
            assertEquals(bridge, active.codex.connection)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun multiplePcsHaveIndependentServicesAndCustomPaths() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java).build()
        try {
            val profiles = ServerProfiles(db)
            profiles.addHost("PC A", "192.168.52.99", setOf(RemoteProvider.OLLAMA, RemoteProvider.YASAKANI), scheme = "http")
            profiles.addHost("PC B", "192.168.52.100", setOf(RemoteProvider.STRATA))
            val groups = profiles.groups.first()
            val first = groups.first().connections.associateBy { it.provider }
            assertEquals("http://192.168.52.99:11434", first["ollama"]?.url)
            assertEquals("http://192.168.52.99:8765/v1", first["yasakani"]?.url)
            val second = groups.last()
            val strata = second.connections.single()
            assertEquals("https://192.168.52.100:8080/v1", strata.url)
            val plaintext = runCatching {
                profiles.saveEndpoint(strata.copy(url = "http://192.168.52.100:18080/v1", apiKey = "test-strata"))
            }
            assertTrue(plaintext.exceptionOrNull() is IllegalArgumentException)
            profiles.saveEndpoint(strata.copy(url = "https://192.168.52.100:18080/v1", apiKey = "test-strata"))
            val customUrl = "https://192.168.52.100:9443/team/inference"
            profiles.saveEndpoint(BaseUrl(
                url = customUrl, hostId = second.host.id, provider = RemoteProvider.OPENAI_COMPATIBLE.storageValue,
                label = "Custom Inference", apiKey = "test-custom", exactApiPath = true,
            ))
            val custom = requireNotNull(db.serverProfileDao().findConnection(customUrl))
            profiles.selectEndpoint(custom.endpoint)
            assertEquals(customUrl, db.baseUrlDao().getActive()?.url)
            val settings = StrataConnectionSettings(customUrl, "test-custom", exactApiPath = true)
            assertEquals("$customUrl/", RemoteProvider.OPENAI_COMPATIBLE.toOpenAiCompatibleConfig(customUrl, settings).baseUrl)
            assertNull(RemoteProvider.OPENAI_COMPATIBLE.toOpenAiCompatibleConfig(strata.url, settings).defaultApiKey)
            db.modelPreferenceDao().upsert(SelectedModel(customUrl, "my-custom-model"))
            profiles.saveHost(second.host.copy(address = "192.168.52.101"))
            assertNull(db.baseUrlDao().getActive())
            assertEquals("", RetrofitClient.currentBaseUrl())
            assertEquals("my-custom-model",
                db.modelPreferenceDao().getByBaseUrl(customUrl.replace(".100:", ".101:"))?.modelName)
            val staleSelection = runCatching { profiles.selectEndpoint(custom.endpoint) }
            assertTrue(staleSelection.exceptionOrNull() is IllegalArgumentException)
            val moved = requireNotNull(db.serverProfileDao().findConnection(customUrl.replace(".100:", ".101:")))
            profiles.selectEndpoint(moved.endpoint)
            profiles.deleteHost(second.host.id)
            assertEquals(2, db.baseUrlDao().getAll().size)
            assertNull(db.baseUrlDao().getActive())
            assertEquals("", RetrofitClient.currentBaseUrl())
            profiles.selectEndpoint(first.getValue("ollama"))
            assertEquals(first.getValue("ollama").url, db.baseUrlDao().getActive()?.url)
            profiles.deleteEndpoint(first.getValue("ollama").id)
            assertNull(db.baseUrlDao().getActive())
            assertEquals("", RetrofitClient.currentBaseUrl())
        } finally {
            db.close()
        }
    }
}
