package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class OpenAiConnectionSettingsTest {
    @Test
    fun `OpenAI Strata and PC keys remain separate even at the same URL`() = runBlocking {
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousStrata = settings.strataConnectionSettingsFlow.first()
        val previousOpenAi = settings.openAiConnectionSettingsFlow.first()
        val previousCodex = settings.codexExecutionSettingsFlow.first().connection
        val url = "http://pc.test:8765/v1"
        val strata = StrataConnectionSettings(url, "strata-fixture")
        val openAi = StrataConnectionSettings(url, "yasakani-fixture")
        val codex = StrataConnectionSettings(url, "pc-bridge-fixture")
        try {
            settings.saveStrataConnectionSettings(strata)
            settings.saveCodexConnectionSettings(codex)
            settings.saveOpenAiConnectionSettings(openAi.copy(apiKey = "  ${openAi.apiKey}  "))
            for ((provider, expected) in listOf(
                RemoteProvider.OPENAI_COMPATIBLE to openAi,
                RemoteProvider.STRATA to strata,
                RemoteProvider.CODEX to codex,
                RemoteProvider.OPENAI_COMPATIBLE to openAi,
            )) {
                settings.saveRemoteProvider(provider)
                val connection = settings.remoteConnectionSettingsFlow.first()
                assertEquals(expected, connection)
                assertEquals(expected.apiKey, provider.toOpenAiCompatibleConfig(url, connection).defaultApiKey)
            }
            val openAiRequest = settings.connectionSettingsFor(RemoteProvider.OPENAI_COMPATIBLE)
            val strataRequest = settings.connectionSettingsFor(RemoteProvider.STRATA)
            val codexRequest = settings.connectionSettingsFor(RemoteProvider.CODEX)
            settings.saveRemoteProvider(RemoteProvider.STRATA)
            assertEquals(openAi, openAiRequest.first())
            settings.saveRemoteProvider(RemoteProvider.OPENAI_COMPATIBLE)
            assertEquals(strata, strataRequest.first())
            assertEquals(codex, codexRequest.first())
            assertEquals(StrataConnectionSettings(), settings.connectionSettingsFor(RemoteProvider.LM_STUDIO).first())
            val changed = StrataConnectionSettings("http://other.test:8765/v1", "other-fixture")
            settings.saveOpenAiConnectionSettings(changed)
            assertEquals(changed, settings.openAiConnectionSettingsFlow.first())
            assertEquals(strata, settings.strataConnectionSettingsFlow.first())
            assertEquals(codex, settings.codexExecutionSettingsFlow.first().connection)
            assertNull(RemoteProvider.OPENAI_COMPATIBLE.toOpenAiCompatibleConfig(url,
                openAiRequest.first()).defaultApiKey)
        } finally {
            settings.saveOpenAiConnectionSettings(previousOpenAi)
            settings.saveStrataConnectionSettings(previousStrata)
            settings.saveCodexConnectionSettings(previousCodex)
            settings.saveRemoteProvider(previousProvider)
        }
    }
}
