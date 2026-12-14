package io.github.ninbyo02.lami.viewmodels

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.room.Room
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.entity.SelectedModel
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.migrateLegacyCodexConnection
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class CodexPcInstrumentedTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @Test
    fun switchingProvidersKeepsTheirCredentialsSeparate() = runBlocking {
        val settings = SettingsPreferences(app)
        val strata = StrataConnectionSettings("http://strata.test:18080/v1", "strata-fixture")
        val codex = StrataConnectionSettings("http://codex.test:18081/v1", "codex-fixture")
        settings.saveStrataConnectionSettings(strata)
        settings.saveCodexConnectionSettings(codex)
        settings.saveRemoteProvider(RemoteProvider.CODEX)
        assertEquals(codex, settings.remoteConnectionSettingsFlow.first())
        settings.saveRemoteProvider(RemoteProvider.STRATA)
        assertEquals(strata, settings.remoteConnectionSettingsFlow.first())
        settings.saveCodexEnabled(true)
        assertEquals(codex, settings.codexExecutionSettingsFlow.first().connection)
        settings.saveCodexEnabled(false)
        assertEquals(RemoteProvider.STRATA, settings.remoteProviderFlow.first())
        assertEquals(strata, settings.remoteConnectionSettingsFlow.first())
    }

    @Test
    fun installedPcCodexExecutesAndContinuesAnAndroidConversation() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("codexLiveTest") == "1")
        val config = liveConfig()
        val models = fetchAvailableModelsFromServer(config.sourceUrl, config.provider)
        assertTrue(models.any { it.name == config.model })
        val conversation = "android-codex-verification:${SystemClock.elapsedRealtimeNanos()}"
        val marker = "LAMI_ANDROID_CODEX_${SystemClock.elapsedRealtime()}"
        val first = request(config, conversation,
            "PCとの接続テストです。作業フォルダーの android-local-${config.provider.storageValue}-check.txt に $marker と書き込み、読み返してください。会話の合言葉は「緑の星」です。最後に読み返した文字列だけを返してください。")
        assertTrue(first, first.contains(marker))
        val second = request(config, conversation,
            "先ほどの合言葉を答え、先ほど作ったファイルを実際に読み返して内容も答えてください。")
        assertTrue(second, second.contains("緑の星"))
        assertTrue(second, second.contains(marker))
    }

    @Test
    fun legacyConnectionMigratesWithoutLosingInferenceModelsOrKeys() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val settings = SettingsPreferences(app)
        val strata = "http://pc.test:18080/v1"
        val lemonade = "http://pc.test:13305"
        val bridge = "http://pc.test:18081/v1"
        try {
            db.baseUrlDao().insert(BaseUrl(1, lemonade, false))
            db.baseUrlDao().insert(BaseUrl(2, strata, false))
            db.baseUrlDao().insert(BaseUrl(3, bridge, true))
            db.modelPreferenceDao().upsert(SelectedModel(strata, "chosen-qwen"))
            db.modelPreferenceDao().upsert(SelectedModel(lemonade, "chosen-gemma"))
            db.modelPreferenceDao().upsert(SelectedModel(bridge, "codex-pc"))
            settings.saveStrataConnectionSettings(StrataConnectionSettings(strata, "strata-fixture"))
            settings.saveCodexConnectionSettings(StrataConnectionSettings(bridge, "codex-fixture"))
            settings.saveCodexEnabled(false)
            settings.saveRemoteProvider(RemoteProvider.CODEX)
            migrateLegacyCodexConnection(db, settings)
            assertEquals(RemoteProvider.STRATA, settings.remoteProviderFlow.first())
            assertEquals(null, db.baseUrlDao().getActive())
            assertEquals("chosen-qwen", db.modelPreferenceDao().getByBaseUrl(strata)!!.modelName)
            assertEquals("chosen-gemma", db.modelPreferenceDao().getByBaseUrl(lemonade)!!.modelName)
            assertEquals(2, db.baseUrlDao().getAll().size)
            assertTrue(!settings.codexExecutionSettingsFlow.first().enabled)
            assertEquals("codex-fixture", settings.codexExecutionSettingsFlow.first().connection.apiKey)
            settings.saveCodexEnabled(false)
            migrateLegacyCodexConnection(db, settings)
            assertTrue(!settings.codexExecutionSettingsFlow.first().enabled)
        } finally { db.close() }
    }

    private data class LiveConfig(val connection: StrataConnectionSettings, val provider: RemoteProvider, val sourceUrl: String, val model: String)

    @Test
    fun legacyConnectionKeepsTheSavedOllamaModelAvailableForSelection() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val settings = SettingsPreferences(app)
        val ollama = "http://pc.test:11434"
        val bridge = "http://pc.test:18081/v1"
        try {
            db.baseUrlDao().insert(BaseUrl(1, ollama, false))
            db.baseUrlDao().insert(BaseUrl(2, bridge, true))
            db.modelPreferenceDao().upsert(SelectedModel(ollama, "gpt-oss:20b"))
            settings.saveStrataConnectionSettings(StrataConnectionSettings())
            settings.saveCodexConnectionSettings(StrataConnectionSettings(bridge, "codex-fixture"))
            settings.saveRemoteProvider(RemoteProvider.CODEX)
            migrateLegacyCodexConnection(db, settings)
            assertEquals(RemoteProvider.OLLAMA, settings.remoteProviderFlow.first())
            assertEquals(null, db.baseUrlDao().getActive())
            assertEquals("gpt-oss:20b", db.modelPreferenceDao().getByBaseUrl(ollama)!!.modelName)
            assertTrue(!settings.codexExecutionSettingsFlow.first().enabled)
        } finally { db.close() }
    }

    private fun liveConfig(): LiveConfig {
        val data = JSONObject(app.filesDir.resolve("codex-connection-setup.json").readText())
        return LiveConfig(StrataConnectionSettings(data.getString("url"), data.getString("token")),
            RemoteProvider.fromStorage(data.getString("sourceProvider")), data.getString("sourceUrl"), data.getString("sourceModel"))
    }

    private fun request(live: LiveConfig, conversation: String, text: String): String {
        val body = buildOpenAiCompatibleChatRequest(live.model, text)
        val config = prepareCodexRequest(body, live.provider, live.provider.toOpenAiCompatibleConfig(live.sourceUrl),
            CodexExecutionSettings(true, live.connection), conversation)
        val connection = URL(config.baseUrl + "chat/completions").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 300_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Authorization", "Bearer ${config.defaultApiKey}")
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            assertEquals(200, connection.responseCode)
            val answer = StringBuilder()
            var completed = false
            connection.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val chunk = parseOpenAiCompatibleStreamingLine(line) ?: continue
                    chunk.model?.let { assertEquals(live.model, it) }
                    chunk.text?.let(answer::append)
                    if (chunk.done) { completed = true; break }
                }
            }
            assertTrue("Codex did not finish its response", completed)
            return answer.toString()
        } finally {
            connection.disconnect()
        }
    }
}
