package io.github.ninbyo02.lami.ui.components

import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LamiAvatarLatencyTest {
    @Test
    fun latencyMsToQualityLevel_mapsThresholds() {
        assertEquals(0, latencyMsToQualityLevel(null))
        assertEquals(4, latencyMsToQualityLevel(0L))
        assertEquals(4, latencyMsToQualityLevel(120L))
        assertEquals(3, latencyMsToQualityLevel(121L))
        assertEquals(3, latencyMsToQualityLevel(250L))
        assertEquals(2, latencyMsToQualityLevel(251L))
        assertEquals(2, latencyMsToQualityLevel(500L))
        assertEquals(1, latencyMsToQualityLevel(501L))
    }

    @Test
    fun formatLatencyText_formatsNullAndMillis() {
        assertEquals("--ms", formatLatencyText(null))
        assertEquals("84ms", formatLatencyText(84L))
    }

    @Test
    fun connectionLabelReflectsTheCurrentProbeResult() {
        assertEquals("接続中", connectionMeasurementLabel(null))
        assertEquals("接続OK", connectionMeasurementLabel(ConnectionMeasurement(84L, 1_000L)))
        assertEquals("接続失敗", connectionMeasurementLabel(ConnectionMeasurement(null, 2_000L)))
    }

    @Test
    fun eachProviderMeasuresItsOwnModelEndpointWithItsOwnCredentials() = runBlocking {
        for (provider in RemoteProvider.entries) {
            LatencyServer().use { server ->
                val settings = when (provider) {
                    RemoteProvider.OLLAMA, RemoteProvider.LAMI_TERMUX ->
                        StrataConnectionSettings(server.origin, "native-fixture-key", exactApiPath = true)
                    else -> StrataConnectionSettings(server.origin, "strata-fixture-key")
                }
                val latency = measureConnectionLatency(server.origin, provider, settings)
                assertNotNull(provider.displayName, latency)
                assertTrue(latency!! >= 0)
                val request = server.nextRequest()
                val path = when (provider) {
                    RemoteProvider.OLLAMA, RemoteProvider.LAMI_TERMUX -> "/api/tags"
                    RemoteProvider.LEMONADE -> "/api/v1/models"
                    else -> "/v1/models"
                }
                assertEquals(provider.displayName, "GET $path HTTP/1.1", request.line)
                assertEquals("application/json", request.headers["accept"])
                val authorization = when (provider) {
                    RemoteProvider.OLLAMA, RemoteProvider.LAMI_TERMUX -> "Bearer native-fixture-key"
                    RemoteProvider.STRATA, RemoteProvider.CODEX, RemoteProvider.OPENAI_COMPATIBLE, RemoteProvider.YASAKANI ->
                        "Bearer strata-fixture-key"
                    RemoteProvider.LEMONADE, RemoteProvider.LM_STUDIO, RemoteProvider.VLLM -> null
                }
                assertEquals(provider.displayName, authorization, request.headers["authorization"])
                assertEquals(1, server.requests.get())
            }
        }
    }

    @Test
    fun strataKeepsTheConfiguredPrefixWithoutDuplicatingTheVersionPath() = runBlocking {
        LatencyServer().use { server ->
            val settings = StrataConnectionSettings("${server.origin}/gateway", "strata-fixture-key")
            assertNotNull(measureConnectionLatency("${server.origin}/gateway/v1/", RemoteProvider.STRATA, settings))
            val request = server.nextRequest()
            assertEquals("GET /gateway/v1/models HTTP/1.1", request.line)
            assertEquals("Bearer strata-fixture-key", request.headers["authorization"])
        }
    }

    @Test
    fun strataCredentialsAreNotSentToADifferentEndpoint() = runBlocking {
        LatencyServer().use { server ->
            val settings = StrataConnectionSettings("${server.origin}/private", "strata-fixture-key")
            assertNotNull(measureConnectionLatency(server.origin, RemoteProvider.STRATA, settings))
            assertNull(server.nextRequest().headers["authorization"])
        }
    }

    @Test
    fun failedAndRedirectedRequestsDoNotReportLatencyOrFollowTheRedirect() = runBlocking {
        for (status in listOf(401, 503, 302)) {
            LatencyServer(status, "Location: /redirected\r\n").use { server ->
                val settings = StrataConnectionSettings(server.origin, "strata-fixture-key")
                assertNull(measureConnectionLatency(server.origin, RemoteProvider.STRATA, settings))
                assertEquals("GET /v1/models HTTP/1.1", server.nextRequest().line)
                assertEquals(1, server.requests.get())
            }
        }
    }

    @Test
    fun unconfiguredServerHasNoLatency() = runBlocking {
        assertNull(measureConnectionLatency(" ", RemoteProvider.STRATA))
    }

    @Test
    fun yasakaniHealthReportsFullVramCountersAndTheLoadedContext() = runBlocking {
        val body = """{
            "component":"yasakani-gpu-adapter",
            "gpu_memory":{"total_bytes":34208743424,"used_bytes":28521267200},
            "context":{"limit_tokens":786432,"active_tokens":524288,"automatic":true}
        }""".trimIndent()
        LatencyServer(body = body).use { server ->
            val baseUrl = "${server.origin}/gateway/v1"
            val settings = StrataConnectionSettings(baseUrl, "yasakani-fixture-key", exactApiPath = true)
            val status = readYasakaniGpuStatus(baseUrl, settings)
            assertEquals(YasakaniGpuStatus(28521267200L, 34208743424L, 786432, 524288, true), status)
            val request = server.nextRequest()
            assertEquals("GET /gateway/v1/health HTTP/1.1", request.line)
            assertEquals("Bearer yasakani-fixture-key", request.headers["authorization"])
            assertEquals(1, server.requests.get())
        }
    }

    @Test
    fun yasakaniConnectionWithoutVramTelemetryDoesNotDisplayZeroUsage() = runBlocking {
        LatencyServer(body = """{"component":"yasakani-gpu-adapter","loaded":false}""").use { server ->
            val settings = StrataConnectionSettings(server.origin, "yasakani-fixture-key")
            assertNull(readYasakaniGpuStatus(server.origin, settings))
            assertEquals("GET /v1/health HTTP/1.1", server.nextRequest().line)
        }
    }
}

private data class LatencyRequest(val line: String, val headers: Map<String, String>)

private class LatencyServer(status: Int = 200, headers: String = "", body: String = "{\"data\":[]}") : AutoCloseable {
    private val listener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    val origin = "http://127.0.0.1:${listener.localPort}"
    val requests = AtomicInteger()
    private val captured = LinkedBlockingQueue<LatencyRequest>()
    private val failure = AtomicReference<Throwable?>()
    private val bodyBytes = body.toByteArray(Charsets.UTF_8)
    private val worker = Thread({
        try {
            while (!listener.isClosed) {
                listener.accept().use { socket ->
                    socket.soTimeout = 2_000
                    val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    val line = requireNotNull(input.readLine())
                    val requestHeaders = mutableMapOf<String, String>()
                    while (true) {
                        val header = requireNotNull(input.readLine())
                        if (header.isEmpty()) break
                        requestHeaders[header.substringBefore(':').lowercase()] = header.substringAfter(':').trim()
                    }
                    requests.incrementAndGet()
                    captured.put(LatencyRequest(line, requestHeaders))
                    socket.getOutputStream().apply {
                        write(("HTTP/1.1 $status Fixture\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${bodyBytes.size}\r\nConnection: close\r\n$headers\r\n").toByteArray(Charsets.US_ASCII))
                        write(bodyBytes)
                        flush()
                    }
                }
            }
        } catch (error: Throwable) {
            if (error !is SocketException || !listener.isClosed) failure.set(error)
        }
    }, "connection-latency-loopback").apply { isDaemon = true; start() }

    fun nextRequest(): LatencyRequest = requireNotNull(captured.poll(2, TimeUnit.SECONDS)) { "No connection probe received" }

    override fun close() {
        listener.close()
        worker.join(2_000)
        assertTrue("Loopback worker stopped", !worker.isAlive)
        failure.get()?.let { throw AssertionError("Connection probe fixture failed", it) }
    }
}
