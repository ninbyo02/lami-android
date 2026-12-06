package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Actual HTTP framing only, on loopback. No LLM, device, credentials or transmission ports. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RemoteControlChatHttpModelTest {
    @Test fun ollamaPlannerUsesItsGenerateEndpointWithoutOrdinaryChatHistory() = runBlocking {
        val plan = """{"question":"どの照明ですか？"}"""
        Server(JSONObject().put("response", plan).toString()).use { server ->
            assertEquals(plan, RemoteControlChatHttpModel(server.url, RemoteProvider.OLLAMA, "fake-model").generate("専用計画"))
            val request = server.requests.poll(2, TimeUnit.SECONDS)!!
            assertEquals("POST /api/generate HTTP/1.1", request.line)
            val body = JSONObject(request.body)
            assertEquals("専用計画", body.getString("prompt"))
            assertFalse(body.getBoolean("stream"))
            assertEquals(384, body.getJSONObject("options").getInt("num_predict"))
            assertFalse(body.has("messages"))
        }
    }

    @Test fun openAiCompatibleAndLemonadeUseDedicatedNonStreamingMessages() = runBlocking {
        val plan = """{"tool":"list_devices","arguments":{}}"""
        val body = JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", plan)))).toString()
        listOf(RemoteProvider.OPENAI_COMPATIBLE, RemoteProvider.LEMONADE).forEach { provider ->
            Server(body).use { server ->
                val base = server.url + if (provider == RemoteProvider.LEMONADE) "api/v1/" else "v1/"
                assertEquals(plan, RemoteControlChatHttpModel(base, provider, "fake-model").generate("一覧を計画"))
                val request = server.requests.poll(2, TimeUnit.SECONDS)!!
                assertEquals("POST /${if (provider == RemoteProvider.LEMONADE) "api/" else ""}v1/chat/completions HTTP/1.1", request.line)
                val json = JSONObject(request.body)
                assertEquals(1, json.getJSONArray("messages").length())
                assertEquals("一覧を計画", json.getJSONArray("messages").getJSONObject(0).getString("content"))
                assertFalse(json.getBoolean("stream"))
                assertEquals(384, json.getInt("max_tokens"))
                if (provider == RemoteProvider.LEMONADE) assertEquals("Bearer lemonade", request.headers["authorization"])
                else assertFalse(request.headers.containsKey("authorization"))
            }
        }
    }

    @Test fun errorsAndNonTextToolOnlyResponsesAreNotConvertedIntoExecutionPlans() = runBlocking {
        listOf(503 to "unavailable", 200 to """{"choices":[{"message":{"tool_calls":[]}}]}""").forEach { (status, response) ->
            Server(response, status).use { server ->
                try {
                    RemoteControlChatHttpModel(server.url + "v1/", RemoteProvider.OPENAI_COMPATIBLE, "fake-model").generate("計画")
                    fail("An invalid response was accepted")
                } catch (_: Exception) { }
                assertNotNull(server.requests.poll(2, TimeUnit.SECONDS))
                assertNull(server.requests.poll(100, TimeUnit.MILLISECONDS))
            }
        }
    }

    private data class Request(val line: String, val headers: Map<String, String>, val body: String)
    private class Server(private val response: String, private val status: Int = 200) : AutoCloseable {
        private val listener = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${listener.localPort}/"
        val requests = LinkedBlockingQueue<Request>()
        private val failure = AtomicReference<Throwable?>()
        private val thread = Thread({
            try {
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream()
                    val first = line(input)
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val value = line(input); if (value.isEmpty()) break
                        val split = value.indexOf(':'); require(split > 0)
                        headers[value.substring(0, split).lowercase(Locale.ROOT)] = value.substring(split + 1).trim()
                    }
                    val bytes = ByteArray(headers.getValue("content-length").toInt())
                    var read = 0
                    while (read < bytes.size) { val count = input.read(bytes, read, bytes.size - read); require(count > 0); read += count }
                    requests.put(Request(first, headers, bytes.toString(Charsets.UTF_8)))
                    val reply = response.toByteArray(Charsets.UTF_8)
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 $status Fixture\r\nContent-Type: application/json\r\nContent-Length: ${reply.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        write(reply); flush()
                    }
                }
            } catch (error: Throwable) { if (!listener.isClosed) failure.set(error) }
        }, "appliance-model-loopback").apply { isDaemon = true; start() }
        override fun close() { listener.close(); thread.join(2_000); assertFalse(thread.isAlive); failure.get()?.let { throw AssertionError("Loopback failed", it) } }
        private fun line(input: InputStream): String {
            val result = StringBuilder()
            while (true) { val next = input.read(); require(next >= 0 && result.length < 16_384); if (next == 10) return result.toString().removeSuffix("\r"); result.append(next.toChar()) }
        }
    }
}
