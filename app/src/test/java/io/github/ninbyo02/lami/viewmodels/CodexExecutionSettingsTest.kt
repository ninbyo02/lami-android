package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.codex.CodexConversation
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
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
    fun legacyRequestSendsTheOpaqueIdAndExistingLookupKeysWithoutTheAndroidId() = runBlocking {
        val legacyAndroidId = "a1b2c3d4e5f60718"
        val conversation = CodexConversation("cc57af0a-7307-4bcb-9e8c-ac1f9c943a7d") { "lami:$legacyAndroidId:7" }
        val preflight = AtomicReference<String>()
        val authorization = AtomicReference<String>()
        val oldBridge = AtomicBoolean(false)
        LocalStreamingChatServer(management = { line, headers, body ->
            check(line.startsWith("POST /v1/conversation-migration "))
            preflight.set(body)
            authorization.set(Regex("(?im)^Authorization: *([^\r\n]+)").find(headers)?.groupValues?.get(1))
            val suffix = """, "strata", "http://127.0.0.1:18080/v1", "\u30e2\u30c7\u30eb\ud83d\ude42"]"""
            val result = JSONObject().put("session_key_suffix", suffix)
                .put("session_key_scope", "fixture-scope")
            if (oldBridge.get()) 404 to JSONObject() else 200 to result
        }).use { server ->
            val settings = CodexExecutionSettings(true, StrataConnectionSettings(server.url, "fixture-key"))
            val provider = RemoteProvider.STRATA
            val source = provider.toOpenAiCompatibleConfig("http://127.0.0.1:18080/v1")
            val request = buildOpenAiCompatibleChatRequest("モデル🙂", "作業して")
            val endpoint = prepareCodexRequest(request, provider, source, settings, conversation.id)
            attachLegacyCodexKeys(request, endpoint, conversation, "")
            assertEquals("Bearer fixture-key", authorization.get())
            assertEquals(setOf("model", "lami_codex"), JSONObject(preflight.get()).keys().asSequence().toSet())
            assertEquals(conversation.id, request.getString("user"))
            assertFalse(preflight.get().contains(legacyAndroidId))
            assertFalse(request.toString().contains(legacyAndroidId))
            val route = request.getJSONObject("lami_codex")
            assertEquals("646e5b73484cf846d7ccd100ea39b5de89fde0f39984fe9b373435f072245884", route.getString("legacy_chat_key"))
            assertEquals("a37921b4f40e55ff0104f6f49b9046ddf2e8fc3aa7a1d57b6d8beb316e277315", route.getString("legacy_session_key"))
            assertEquals("fixture-scope", route.getString("legacy_session_scope"))

            oldBridge.set(true)
            val olderRequest = buildOpenAiCompatibleChatRequest("モデル🙂", "作業して")
            prepareCodexRequest(olderRequest, provider, source, settings, conversation.id)
            attachLegacyCodexKeys(olderRequest, endpoint, conversation, "")
            assertEquals(conversation.id, olderRequest.getString("user"))
            assertFalse(olderRequest.toString().contains(legacyAndroidId))
            assertFalse(olderRequest.getJSONObject("lami_codex").has("legacy_session_key"))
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
