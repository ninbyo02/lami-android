package io.github.ninbyo02.remotest

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/** Runs receive() with Android's actual JSON/HTTP implementations, without contacting a Remo. */
@RunWith(AndroidJUnit4::class)
class RemoLocalClientInstrumentedTest {
    @Test
    fun receiveParsesValidSignalWithAndroidRuntime() {
        val expected = RemoSignal("us", 36, listOf(2523, 2717, 786, 903))
        val responses = mutableListOf<RemoHttpResponse>()
        withResponse(expected.toJson(), onResponse = { responses.add(it) }) { client ->
            assertEquals(expected, client.receive())
            assertEquals(
                listOf(
                    RemoHttpResponse(
                        "GET", 200, "application/json; charset=utf-8", null, expected.toJson(),
                        contentLength = expected.toJson().toByteArray(Charsets.UTF_8).size.toLong(),
                    ),
                ),
                responses,
            )
        }
    }

    @Test
    fun receiveAcceptsEmptyObjectIncludingWhitespaceWithAndroidRuntime() {
        // An unescaped closing brace previously passed on the JVM but threw on Android ICU.
        listOf("{}", "{ \t\r\n }", " \n{\t}\n ").forEach { body ->
            withResponse(body) { client -> assertNull(client.receive()) }
        }
    }

    @Test
    fun receiveAcceptsEmptyBodyAndNullWithAndroidRuntime() {
        listOf("", " \r\n\t ", "null").forEach { body ->
            withResponse(body) { client -> assertNull(client.receive()) }
        }
    }

    @Test
    fun receiveRejectsInvalidSignalWithAndroidRuntime() {
        listOf("not-json", "{} trailing", "{\"format\":\"us\",\"freq\":36,\"data\":[]}").forEach { body ->
            withResponse(body) { client ->
                val error = assertThrows(RemoException::class.java) { client.receive() }
                assertEquals(RemoErrorKind.INVALID_RESPONSE, error.kind)
            }
        }
    }

    @Test
    fun missingMalformedAndInvalidFieldsHaveDistinctAndroidDiagnosesAndRetainRawBody() {
        val cases = listOf(
            Triple("{\"freq\":38,\"data\":[560]}", RemoSignalParseError.MISSING_FIELD, "format"),
            Triple("{\"format\":\"us\",\"data\":[560]}", RemoSignalParseError.MISSING_FIELD, "freq"),
            Triple("{\"format\":\"us\",\"freq\":38}", RemoSignalParseError.MISSING_FIELD, "data"),
            Triple("{\"format\":\"us\",\"freq\":38,\"data\":[560,", RemoSignalParseError.MALFORMED_JSON, null),
            Triple("{\"format\":\"us\",\"freq\":38,\"data\":[560]", RemoSignalParseError.MALFORMED_JSON, null),
            Triple("[]", RemoSignalParseError.INVALID_ROOT, null),
            Triple("{} trailing", RemoSignalParseError.INVALID_ROOT, null),
            Triple("{\"format\":null,\"freq\":38,\"data\":[560]}", RemoSignalParseError.INVALID_FIELD, "format"),
            Triple("{\"format\":\"us\",\"freq\":\"38\",\"data\":[560]}", RemoSignalParseError.INVALID_FIELD, "freq"),
            Triple("{\"format\":\"us\",\"freq\":38,\"data\":[]}", RemoSignalParseError.INVALID_FIELD, "data"),
            Triple("{\"format\":\"us\",\"freq\":38,\"data\":[560,\"1690\"]}", RemoSignalParseError.INVALID_FIELD, "data[1]"),
        )
        cases.forEach { (json, kind, field) ->
            val body = " \r\n$json\n "
            val responses = mutableListOf<RemoHttpResponse>()
            withResponse(body, serverHeader = "Remo/1.0.79", onResponse = { responses.add(it) }) { client ->
                val error = assertThrows(RemoException::class.java) { client.receive() }
                assertEquals(RemoErrorKind.INVALID_RESPONSE, error.kind)
                val cause = error.cause as RemoSignalParseException
                assertEquals("Parse category for $json", kind, cause.kind)
                assertEquals("Parse field for $json", field, cause.field)
                val expectedResponse = RemoHttpResponse(
                    "GET", 200, "application/json; charset=utf-8", "Remo/1.0.79", body,
                    contentLength = body.toByteArray(Charsets.UTF_8).size.toLong(),
                )
                assertEquals(expectedResponse, error.response)
                assertEquals(listOf(expectedResponse), responses)
            }
        }
    }

    @Test
    fun nonJsonAndroidResponseRetainsContentTypeAndOriginalBody() {
        val body = "\r\n<html><body>Nature Remo の応答ではありません</body></html>\n"
        withResponse(body, contentType = "text/html") { client ->
            val error = assertThrows(RemoException::class.java) { client.receive() }
            assertEquals(RemoErrorKind.INVALID_RESPONSE, error.kind)
            assertEquals(
                RemoHttpResponse("GET", 200, "text/html", null, body, contentLength = body.toByteArray(Charsets.UTF_8).size.toLong()),
                error.response,
            )
        }
    }

    @Test
    fun androidHttp404RetainsRawResponseAndRemainsAnHttpError() {
        val body = " \nNo buffered signal\n"
        val responses = mutableListOf<RemoHttpResponse>()
        withResponse(
            body,
            statusCode = 404,
            contentType = "text/plain",
            serverHeader = "Remo/1.0.79",
            onResponse = { responses.add(it) },
        ) { client ->
            val error = assertThrows(RemoException::class.java) { client.receive() }
            assertEquals(RemoErrorKind.HTTP, error.kind)
            assertEquals(404, error.httpStatus)
            val expectedResponse = RemoHttpResponse(
                "GET", 404, "text/plain", "Remo/1.0.79", body,
                contentLength = body.toByteArray(Charsets.UTF_8).size.toLong(),
            )
            assertEquals(expectedResponse, error.response)
            assertEquals(listOf(expectedResponse), responses)
        }
    }

    /** One local GET per fixture; no activity, preferences, or actual IR transmission is involved. */
    private fun withResponse(
        body: String,
        statusCode: Int = 200,
        contentType: String = "application/json; charset=utf-8",
        serverHeader: String? = null,
        onResponse: ((RemoHttpResponse) -> Unit)? = null,
        action: (RemoLocalClient) -> Unit,
    ) {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val requestLine = AtomicReference<String?>()
        val requestHeaders = AtomicReference<Map<String, String>?>()
        val serverFailure = AtomicReference<Throwable?>()
        val serverThread = Thread({
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 2_000
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    requestLine.set(reader.readLine())
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: error("Incomplete local HTTP request")
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        require(colon > 0) { "Invalid local HTTP header" }
                        headers[line.substring(0, colon).lowercase()] = line.substring(colon + 1).trim()
                    }
                    requestHeaders.set(headers)
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    val header = "HTTP/1.1 $statusCode Test\r\n" +
                        "Content-Type: $contentType\r\n" +
                        (serverHeader?.let { "Server: $it\r\n" } ?: "") +
                        "Content-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    socket.getOutputStream().apply {
                        write(header.toByteArray(Charsets.US_ASCII))
                        write(bytes)
                        flush()
                    }
                }
            } catch (error: Throwable) {
                serverFailure.set(error)
            }
        }, "remo-android-loopback-test").apply { isDaemon = true; start() }

        try {
            action(RemoLocalClient("127.0.0.1:${server.localPort}", onResponse))
            serverThread.join(1_000)
            assertFalse("Local HTTP fixture did not finish", serverThread.isAlive)
            serverFailure.get()?.let { throw AssertionError("Local HTTP fixture failed", it) }
            assertEquals("GET /messages HTTP/1.1", requestLine.get())
            assertEquals("curl", requestHeaders.get()?.get("x-requested-with"))
        } finally {
            server.close()
            serverThread.interrupt()
            serverThread.join(1_000)
        }
    }
}
