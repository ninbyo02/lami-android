package io.github.ninbyo02.lami.viewmodels

import java.io.DataInputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RemoteToolSupportTest {
    @Test
    fun `each provider performs a synthetic round trip on its configured endpoint`() = runBlocking {
        for (provider in RemoteProvider.entries) {
            lateinit var reference: String
            ToolServer { request ->
                val endpoint = when (provider) {
                    RemoteProvider.OLLAMA, RemoteProvider.LAMI_TERMUX -> "/api/chat"
                    RemoteProvider.LEMONADE -> "/api/v1/chat/completions"
                    else -> "/v1/chat/completions"
                }
                val native = endpoint == "/api/chat"
                assertEquals("POST $endpoint HTTP/1.1", request.line)
                assertEquals("Bearer lemonade".takeIf { provider == RemoteProvider.LEMONADE }, request.headers["authorization"])
                assertEquals("test-model", request.body.getString("model"))
                assertFalse(request.body.getBoolean("stream"))
                assertFalse(request.body.has("server_tools"))
                val messages = request.body.getJSONArray("messages")
                val firstRequest = messages.length() == 1
                if (native) assertFalse(request.body.has("tool_choice"))
                else {
                    assertEquals(if (firstRequest) "auto" else "none", request.body.getString("tool_choice"))
                    if (provider == RemoteProvider.LEMONADE) assertEquals(0, request.body.getInt("temperature"))
                    else assertFalse(request.body.has("temperature"))
                }
                if (native && !firstRequest) {
                    assertFalse(request.body.has("tools"))
                } else {
                    val tools = request.body.getJSONArray("tools")
                    assertEquals(1, tools.length())
                    assertEquals(FUNCTION, tools.getJSONObject(0).getJSONObject("function").getString("name"))
                }
                if (firstRequest) {
                    reference = probeReference(messages)
                    assistant(provider, JSONObject().put("tool_calls", JSONArray().put(call(native, reference))))
                } else {
                    assertEquals(3, messages.length())
                    assertEquals(reference, probeReference(messages))
                    val previous = messages.getJSONObject(1)
                    assertEquals("assistant", previous.getString("role"))
                    val function = previous.getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function")
                    val args = if (native) function.getJSONObject("arguments") else JSONObject(function.getString("arguments"))
                    assertEquals(reference, args.getString("reference"))
                    val result = messages.getJSONObject(2)
                    assertEquals("tool", result.getString("role"))
                    if (native) assertEquals(FUNCTION, result.getString("tool_name"))
                    else assertEquals("fixture-call-id", result.getString("tool_call_id"))
                    val marker = JSONObject(result.getString("content")).getString("code")
                    assertNotEquals(reference, marker)
                    assertFalse(messages.getJSONObject(0).getString("content").contains(marker))
                    assistant(provider, JSONObject().put("content", "The code is $marker."))
                }
            }.use { server ->
                val result = withTimeout(5_000) { probeRemoteToolSupport(provider, server.origin, "test-model") }
                assertEquals(RemoteToolProbeResult(RemoteToolSupport.SUPPORTED), result)
                assertEquals(2, server.requests.get())
            }
        }
    }

    @Test
    fun `recovers a reused connection that closes before the tool result reply`() = runBlocking {
        val references = mutableListOf<String>()
        ToolServer(keepAlive = true, disconnectRequest = 2) { request ->
            val messages = request.body.getJSONArray("messages")
            if (messages.length() == 1) {
                val reference = probeReference(messages)
                references += reference
                assistant(RemoteProvider.LEMONADE, JSONObject()
                    .put("tool_calls", JSONArray().put(call(native = false, reference = reference))))
            } else {
                val marker = JSONObject(messages.getJSONObject(2).getString("content")).getString("code")
                assistant(RemoteProvider.LEMONADE, JSONObject().put("content", marker))
            }
        }.use { server ->
            val result = withTimeout(5_000) { probeRemoteToolSupport(RemoteProvider.LEMONADE, server.origin, "test-model") }
            assertEquals(RemoteToolProbeResult(RemoteToolSupport.SUPPORTED), result)
            assertEquals(3, server.requests.get())
            assertEquals("The validated tool call is not repeated", 1, references.size)
            assertEquals("Recovery uses a fresh connection", 2, server.connections.get())
        }
    }

    @Test
    fun `cancelling a failed connection prevents recovery and further requests`() = runBlocking {
        lateinit var check: Deferred<RemoteToolProbeResult>
        ToolServer(keepAlive = true, disconnectRequest = 2, beforeDisconnect = { check.cancel() }) { request ->
            assistant(RemoteProvider.LEMONADE, JSONObject().put("tool_calls", JSONArray().put(
                call(native = false, reference = probeReference(request.body.getJSONArray("messages"))),
            )))
        }.use { server ->
            check = async(start = CoroutineStart.LAZY) {
                probeRemoteToolSupport(RemoteProvider.LEMONADE, server.origin, "test-model")
            }
            val cancelled = try {
                withTimeout(5_000) { check.await() }
                false
            } catch (_: CancellationException) {
                check.isCancelled
            }
            assertTrue(cancelled)
            assertEquals(2, server.requests.get())
            assertEquals(1, server.connections.get())
        }
    }

    @Test
    fun `wrong structured arguments never receive a synthetic tool result`() = runBlocking {
        ToolServer {
            assistant(RemoteProvider.LEMONADE, JSONObject()
                .put("tool_calls", JSONArray().put(call(native = false, reference = "wrong-reference"))))
        }.use { server ->
            val result = withTimeout(5_000) { probeRemoteToolSupport(RemoteProvider.LEMONADE, server.origin, "test-model") }
            assertEquals(RemoteToolSupport.UNAVAILABLE, result.support)
            assertEquals(RemoteToolProbeFailure.MALFORMED_TOOL_CALL, result.failure)
            assertEquals(1, server.requests.get())
        }
    }

    @Test
    fun `model that never reflects the returned marker remains unverified`() = runBlocking {
        ToolServer { request ->
            val messages = request.body.getJSONArray("messages")
            val response = if (messages.length() == 1) {
                JSONObject().put("tool_calls", JSONArray().put(call(native = false, reference = probeReference(messages))))
            } else {
                JSONObject().put("content", "No verification code was found.")
            }
            assistant(RemoteProvider.LEMONADE, response)
        }.use { server ->
            val result = withTimeout(5_000) { probeRemoteToolSupport(RemoteProvider.LEMONADE, server.origin, "test-model") }
            assertEquals(RemoteToolSupport.UNAVAILABLE, result.support)
            assertEquals(RemoteToolProbeFailure.RESULT_NOT_USED, result.failure)
            assertEquals(2, server.requests.get())
        }
    }

    @Test
    fun `explicit tool rejection is definitive and redirects stay on the configured endpoint`() = runBlocking {
        ToolServer(status = 400) {
            """{"error":"test-model does not support tools"}"""
        }.use { server ->
            val result = withTimeout(5_000) { probeRemoteToolSupport(RemoteProvider.OLLAMA, server.origin, "test-model") }
            assertEquals(RemoteToolSupport.UNSUPPORTED, result.support)
            assertEquals(RemoteToolProbeFailure.EXPLICITLY_UNSUPPORTED, result.failure)
            assertEquals(400, result.httpCode)
        }
        ToolServer(status = 307, headers = "Location: /redirected\r\n") { "{}" }.use { server ->
            val result = withTimeout(5_000) { probeRemoteToolSupport(RemoteProvider.LEMONADE, server.origin, "test-model") }
            assertEquals(RemoteToolSupport.UNAVAILABLE, result.support)
            assertEquals(RemoteToolProbeFailure.SERVER_ERROR, result.failure)
            assertEquals(307, result.httpCode)
            assertEquals(1, server.requests.get())
        }
    }

    @Test
    fun `endpoint rejects embedded credentials and resolves an Ollama API prefix`() {
        assertNull(remoteToolProbeUrl(RemoteProvider.LEMONADE, "http://user:pass@example.test:13305"))
        assertNull(remoteToolProbeUrl(RemoteProvider.LEMONADE, "http://example.test:13305?token=unused"))
        assertEquals("http://example.test:11434/subpath/api/chat", remoteToolProbeUrl(
            RemoteProvider.OLLAMA, "example.test:11434/subpath/api/",
        ).toString())
        assertEquals("http://localhost:13511/api/chat", remoteToolProbeUrl(
            RemoteProvider.LAMI_TERMUX, "http://localhost:13511/",
        ).toString())
    }

    private fun probeReference(messages: JSONArray): String = requireNotNull(
        Regex("ref-[0-9a-f-]+").find(messages.getJSONObject(0).getString("content")),
    ).value

    private fun call(native: Boolean, reference: String): JSONObject {
        val args = JSONObject().put("reference", reference)
        val function = JSONObject().put("name", FUNCTION).put("arguments", if (native) args else args.toString())
        return JSONObject().put("type", "function").put("id", "fixture-call-id").put("function", function)
    }

    private fun assistant(provider: RemoteProvider, content: JSONObject): String {
        content.put("role", "assistant")
        val message = JSONObject().put("message", content)
        return when (provider) {
            RemoteProvider.OLLAMA, RemoteProvider.LAMI_TERMUX -> message.toString()
            else -> JSONObject().put("choices", JSONArray().put(message)).toString()
        }
    }

    private data class WireRequest(val line: String, val headers: Map<String, String>, val body: JSONObject)

    private class ToolServer(
        status: Int = 200,
        headers: String = "",
        keepAlive: Boolean = false,
        disconnectRequest: Int? = null,
        beforeDisconnect: () -> Unit = {},
        reply: (WireRequest) -> String,
    ) : AutoCloseable {
        private val listener = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val origin = "http://127.0.0.1:${listener.localPort}"
        val requests = AtomicInteger()
        val connections = AtomicInteger()
        @Volatile private var activeConnection: Socket? = null
        private val failure = AtomicReference<Throwable?>()
        private val worker = Thread({
            try {
                while (!listener.isClosed) {
                    listener.accept().use { connection ->
                        activeConnection = connection
                        connections.incrementAndGet()
                        connection.soTimeout = 2_000
                        val input = DataInputStream(connection.getInputStream())
                        while (true) {
                            val first = try { readLine(input) } catch (_: EOFException) { break }
                            val requestHeaders = mutableMapOf<String, String>()
                            while (true) {
                                val header = readLine(input)
                                if (header.isEmpty()) break
                                requestHeaders[header.substringBefore(':').lowercase()] = header.substringAfter(':').trim()
                            }
                            val body = ByteArray(requestHeaders.getValue("content-length").toInt()).also(input::readFully)
                            if (requests.incrementAndGet() == disconnectRequest) {
                                beforeDisconnect()
                                break
                            }
                            val content = reply(WireRequest(first, requestHeaders, JSONObject(body.toString(Charsets.UTF_8))))
                                .toByteArray(Charsets.UTF_8)
                            val connectionHeader = if (keepAlive) "keep-alive" else "close"
                            val prefix = "HTTP/1.1 $status Fixture\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${content.size}\r\nConnection: $connectionHeader\r\n$headers\r\n"
                            connection.getOutputStream().apply {
                                write(prefix.toByteArray(Charsets.US_ASCII))
                                write(content)
                                flush()
                            }
                            if (!keepAlive) break
                        }
                        activeConnection = null
                    }
                }
            } catch (error: Throwable) {
                if (error !is SocketException || !listener.isClosed) failure.set(error)
            }
        }, "remote-tool-probe-loopback").apply { isDaemon = true; start() }

        override fun close() {
            listener.close()
            activeConnection?.close()
            worker.join(2_000)
            assertTrue("Loopback worker stopped", !worker.isAlive)
            failure.get()?.let { throw AssertionError("Loopback failed", it) }
        }

        private fun readLine(input: DataInputStream): String = buildString {
            while (true) {
                val byte = input.readUnsignedByte()
                if (byte == 10) break
                if (byte != 13) append(byte.toChar())
            }
        }
    }

    private companion object {
        const val FUNCTION = "lami_probe_lookup"
    }
}
