package io.github.ninbyo02.lami.viewmodels

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class CodexExecutionSettingsTest {
    @Test
    fun executionPreservesTheChosenServiceAndModelAndUsesSeparateBridgeCredentials() {
        val settings = CodexExecutionSettings(true, StrataConnectionSettings("pc.test:18081/v1", "pc-fixture"))
        for (provider in listOf(RemoteProvider.STRATA, RemoteProvider.LEMONADE, RemoteProvider.OLLAMA, RemoteProvider.OPENAI_COMPATIBLE)) {
            val url = when (provider) {
                RemoteProvider.STRATA -> "http://pc.test:18080/v1"
                RemoteProvider.OLLAMA -> "http://pc.test:11434"
                RemoteProvider.OPENAI_COMPATIBLE -> "http://pc.test:8765/v1"
                else -> "http://pc.test:13305"
            }
            val source = provider.toOpenAiCompatibleConfig(url)
            val request = buildOpenAiCompatibleChatRequest("chosen-local-model", "作業して")
            val endpoint = prepareCodexRequest(request, provider, source, settings, "phone:chat1")
            assertEquals("chosen-local-model", request.getString("model"))
            assertEquals(provider.storageValue, request.getJSONObject("lami_codex").getString("provider"))
            assertEquals(CODEX_REGISTERED_PROVIDER_ROUTE, request.getJSONObject("lami_codex").getString("billing_route"))
            assertEquals(source.baseUrl, request.getJSONObject("lami_codex").getString("base_url"))
            assertEquals("https://pc.test:18081/v1/", endpoint.baseUrl)
            assertEquals("pc-fixture", endpoint.defaultApiKey)
            assertEquals("phone:chat1", request.getString("user"))
            assertFalse(request.toString().contains("pc-fixture"))
        }
    }

    @Test
    fun authenticatedBridgeRequiresHttpsOutsideLoopback() {
        val request = JSONObject()
        val source = RemoteProvider.OLLAMA.toOpenAiCompatibleConfig("http://server.local:11434")
        val settings = CodexExecutionSettings(true, StrataConnectionSettings("http://server.local:18081/v1", "fixture"))
        assertThrows(IllegalArgumentException::class.java) {
            prepareCodexRequest(request, RemoteProvider.OLLAMA, source, settings, null)
        }
        assertFalse(request.has("lami_codex"))
    }

    @Test
    fun unsupportedProvidersAndMissingConnectionCannotExecute() {
        assertFalse(CodexExecutionSettings(false).isActive(RemoteProvider.STRATA))
        assertFalse(CodexExecutionSettings(true).isActive(RemoteProvider.LM_STUDIO))
        assertTrue(CodexExecutionSettings(true).isActive(RemoteProvider.OLLAMA))
        assertTrue(CodexExecutionSettings(true).isActive(RemoteProvider.LEMONADE))
        assertTrue(CodexExecutionSettings(true).isActive(RemoteProvider.OPENAI_COMPATIBLE))
        assertThrows(IllegalStateException::class.java) {
            prepareCodexRequest(JSONObject(), RemoteProvider.STRATA,
                RemoteProvider.STRATA.toOpenAiCompatibleConfig("http://pc.test:18080/v1"), CodexExecutionSettings(true), null)
        }
    }
}

