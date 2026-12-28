package io.github.ninbyo02.lami.viewmodels

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RemoteAudioRoutingTest {
    private val lmStudioModels = """
        {"models":[{"type":"llm","publisher":"google","key":"google/gemma4","loaded_instances":[]}]}
    """.trimIndent()
    private val genericModels = """{"object":"list","data":[{"id":"fixture-model","object":"model"}]}"""
    private val llamaCppModels = """
        {"object":"list","data":[{"id":"fixture-model","object":"model","owned_by":"llamacpp","meta":null}]}
    """.trimIndent()

    @Test
    fun `native models probe retains the configured reverse proxy prefix`() {
        assertEquals("https://localhost:1234/api/v1/models", lmStudioNativeModelsUrl("localhost:1234").toString())
        assertEquals(
            "https://example.com/local-lm/api/v1/models",
            lmStudioNativeModelsUrl("https://example.com/local-lm/v1/").toString(),
        )
        assertEquals(
            "https://example.com/local-lm/api/v1/models",
            lmStudioNativeModelsUrl("https://example.com/local-lm/api/v1/").toString(),
        )
        assertNull(lmStudioNativeModelsUrl(""))
    }

    @Test
    fun `identifies LM Studio from its native model shape`() {
        assertTrue(isLmStudioNativeModelsResponse(lmStudioModels))
        assertFalse(isLmStudioNativeModelsResponse("""{"models":[{"name":"other-model"}]}"""))
        assertFalse(isLmStudioNativeModelsResponse("""{"data":[{"id":"google/gemma4"}]}"""))
        assertFalse(isLmStudioNativeModelsResponse("invalid response"))
    }

    @Test
    fun `explicit providers select audio transport without a network probe`() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        LocalStreamingChatServer(management = { line, _, _ ->
            requests += line
            503 to JSONObject()
        }).use { server ->
            val connection = StrataConnectionSettings(server.url)
            for (provider in listOf(RemoteProvider.LM_STUDIO, RemoteProvider.CODEX)) {
                assertEquals(RemoteAudioRoute(provider, true), resolveRemoteAudioRoute(provider, server.url, connection, "fixture-model"))
            }
            for (provider in listOf(RemoteProvider.OLLAMA, RemoteProvider.LEMONADE, RemoteProvider.VLLM)) {
                assertEquals(RemoteAudioRoute(provider, false), resolveRemoteAudioRoute(provider, server.url, connection, "fixture-model"))
            }
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun `compatible audio uses LM Studio transport after a positive native probe`() = runBlocking {
        LocalStreamingChatServer(management = { _, _, _ -> 200 to JSONObject(lmStudioModels) }).use { server ->
            val route = resolveRemoteAudioRoute(
                RemoteProvider.OPENAI_COMPATIBLE, server.url, StrataConnectionSettings(server.url), "fixture-model",
            )
            assertEquals(RemoteAudioRoute(RemoteProvider.LM_STUDIO, true), route)
        }
    }

    @Test
    fun `a refused connection leaves compatible audio on the local transcript route`() = runBlocking {
        val url = LocalStreamingChatServer().use { it.url }
        val route = resolveRemoteAudioRoute(RemoteProvider.OPENAI_COMPATIBLE, url, StrataConnectionSettings(url), "fixture-model")
        assertEquals(RemoteAudioRoute(RemoteProvider.OPENAI_COMPATIBLE, true), route)
    }

    @Test
    fun `HTTP probe failures followed by generic model listings keep audio local`() = runBlocking {
        for (status in listOf(401, 404, 503)) {
            LocalStreamingChatServer(management = { line, _, _ ->
                if (line.startsWith("GET /api/v1/models ")) status to JSONObject() else 200 to JSONObject(genericModels)
            }).use { server ->
                val route = resolveRemoteAudioRoute(
                    RemoteProvider.OPENAI_COMPATIBLE, server.url, StrataConnectionSettings(server.url), "fixture-model",
                )
                assertEquals("HTTP $status", RemoteAudioRoute(RemoteProvider.OPENAI_COMPATIBLE, true), route)
            }
        }
    }

    @Test
    fun `an oversized model listing cannot authorize direct audio`() = runBlocking {
        val oversized = JSONObject(llamaCppModels).put("padding", "x".repeat(128 * 1024))
        LocalStreamingChatServer(management = { line, _, _ ->
            if (line.startsWith("GET /api/v1/models ")) 404 to JSONObject() else 200 to oversized
        }).use { server ->
            val route = resolveRemoteAudioRoute(
                RemoteProvider.OPENAI_COMPATIBLE, server.url, StrataConnectionSettings(server.url), "fixture-model",
            )
            assertEquals(RemoteAudioRoute(RemoteProvider.OPENAI_COMPATIBLE, true), route)
        }
    }

    @Test
    fun `only the selected model can confirm llama cpp at the configured API path`() = runBlocking {
        val requests = CopyOnWriteArrayList<Pair<String, Boolean>>()
        LocalStreamingChatServer(management = { line, headers, _ ->
            val authenticated = headers.lineSequence().any { it.equals("Authorization: Bearer fixture-key", ignoreCase = true) }
            requests += line to authenticated
            when (line.substringBeforeLast(' ')) {
                "GET /custom/v2/models" -> 200 to JSONObject(llamaCppModels)
                else -> 404 to JSONObject()
            }
        }).use { server ->
            val url = "${server.url}/custom/v2"
            val connection = StrataConnectionSettings(url, apiKey = "fixture-key", exactApiPath = true)
            assertEquals(
                RemoteAudioRoute(RemoteProvider.OPENAI_COMPATIBLE, false),
                resolveRemoteAudioRoute(RemoteProvider.OPENAI_COMPATIBLE, url, connection, "fixture-model"),
            )
            assertEquals(
                RemoteAudioRoute(RemoteProvider.OPENAI_COMPATIBLE, true),
                resolveRemoteAudioRoute(RemoteProvider.OPENAI_COMPATIBLE, url, connection, "unconfirmed-model"),
            )
        }
        assertEquals(
            List(2) { listOf("GET /custom/v2/api/v1/models HTTP/1.1" to false, "GET /custom/v2/models HTTP/1.1" to true) }.flatten(),
            requests.toList(),
        )
    }

    @Test
    fun `transcript is appended while retaining the user's question`() {
        assertEquals(
            "短く要約して。\n\n添付音声の文字起こし\nまず左折します。",
            promptWithRemoteAudioTranscript("短く要約して。", "まず左折します。"),
        )
    }
}
