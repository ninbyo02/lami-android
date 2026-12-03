package io.github.ninbyo02.remotest

import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoLocalClientTest {
    private val signal = RemoSignal("us", 38, listOf(2523, 2717, 786, 903, 65535, 0, 8885))

    @Test
    fun getUsesDocumentedPathAndRequiredHeaderAndCanReturnSameLatestSignal() {
        val responses = mutableListOf<RemoHttpResponse>()
        withServer(body = signal.toJson(), onResponse = { responses.add(it) }) { client, requests ->
            assertEquals(signal, client.receive())
            assertEquals(signal, client.receive())
            repeat(2) {
                val request = requests.poll(1, TimeUnit.SECONDS)!!
                assertEquals("GET", request.method)
                assertEquals("/messages", request.path)
                assertEquals("curl", request.header("X-Requested-With"))
                assertEquals("", request.body)
                assertNull(request.header("Expect"))
            }
            assertEquals(2, responses.size)
            responses.forEach { response ->
                assertEquals("GET", response.method)
                assertEquals(200, response.statusCode)
                assertEquals(signal.toJson(), response.body)
            }
        }
    }

    @Test
    fun postWritesJsonAndRequiredHeadersAndAcceptsEmptySuccess() {
        val responses = mutableListOf<RemoHttpResponse>()
        withServer(onResponse = { responses.add(it) }) { client, requests ->
            client.send(signal)
            val request = requests.poll(1, TimeUnit.SECONDS)!!
            assertEquals("POST", request.method)
            assertEquals("/messages", request.path)
            assertEquals("curl", request.header("X-Requested-With"))
            assertEquals("application/json", request.header("Content-Type"))
            assertEquals("close", request.header("Connection"))
            assertNull(request.header("Expect"))
            assertNull(request.header("Accept-Encoding"))
            assertNull(request.header("User-Agent"))
            assertEquals(signal, RemoSignal.parse(request.body))
            assertEquals(request.body.toByteArray(Charsets.UTF_8).size.toString(), request.header("Content-Length"))
            assertEquals(listOf(RemoHttpResponse("POST", 200, null, null, "", contentLength = 0L)), responses)
        }
    }

    @Test
    fun postAcceptsLegacyHttp10CloseDelimitedJsonWithOneRequestPerOperation() {
        val responses = mutableListOf<RemoHttpResponse>()
        withServer(body = "{}", legacyHttp10 = true,
            headers = mapOf("Server" to "Remo/1.0.79-gbbcb0e8", "Content-Type" to "application/json"),
            onResponse = responses::add) { client, requests ->
            repeat(2) { client.send(signal) }
            repeat(2) {
                val request = requests.poll(1, TimeUnit.SECONDS)!!
                assertEquals(signal, RemoSignal.parse(request.body))
                assertEquals("close", request.header("Connection"))
                assertNull(request.header("Transfer-Encoding"))
                assertNull(request.header("Expect"))
            }
            assertNull(requests.poll(100, TimeUnit.MILLISECONDS))
            assertEquals(2, responses.size)
            assertTrue(responses.all { it.statusCode == 200 && it.body == "{}" && it.contentLength == null })
        }
    }

    @Test
    fun additionalQuietTimeIsNotSentAsPartOfThePayload() {
        withServer { client, requests ->
            assertThrows(IllegalArgumentException::class.java) { client.send(signal, additionalQuietUs = -1) }
            assertNull(requests.poll(30, TimeUnit.MILLISECONDS))
            client.send(signal, additionalQuietUs = 109_455)
            val request = requests.poll(1, TimeUnit.SECONDS)!!
            assertEquals("POST", request.method)
            assertEquals(signal.toJson(), request.body)
            assertNull(requests.poll(30, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun postIsNotReplayedFor503RetryAfterZeroOrLostResponseAfterBodyConsumption() {
        withServer(status = 503, headers = mapOf("Retry-After" to "0")) { client, requests ->
            val error = assertThrows(RemoException::class.java) { client.send(signal) }
            assertEquals(503, error.httpStatus)
            assertEquals(signal, RemoSignal.parse(requests.poll(1, TimeUnit.SECONDS)!!.body))
            assertNull("An automatic 503 follow-up repeated the physical command", requests.poll(150, TimeUnit.MILLISECONDS))
        }
        withServer(disconnectAfterRequest = true) { client, requests ->
            val error = assertThrows(RemoException::class.java) { client.send(signal) }
            assertEquals(RemoErrorKind.CONNECTION, error.kind)
            assertEquals(signal, RemoSignal.parse(requests.poll(1, TimeUnit.SECONDS)!!.body))
            assertNull("A lost response repeated the physical command", requests.poll(150, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun diagnosticReadsOnlyAndDistinguishesSignalEmptyAndConfirmedRemo404() {
        withServer(body = signal.toJson()) { client, requests ->
            val result = client.diagnose()
            assertTrue(result.connected)
            assertEquals(RemoLocalDiagnosticStatus.SIGNAL_AVAILABLE, result.status)
            assertEquals(client.endpoint, result.endpoint)
            assertEquals("GET", requests.poll(1, TimeUnit.SECONDS)!!.method)
            assertNull(requests.poll(30, TimeUnit.MILLISECONDS))
        }
        listOf("", "null", "{}", "{ \n }").forEach { body ->
            withServer(body = body, headers = mapOf("Server" to "Remo/1.0.79")) { client, requests ->
                assertEquals(RemoLocalDiagnosticStatus.EMPTY_BUFFER, client.diagnose().status)
                assertEquals("GET", requests.poll(1, TimeUnit.SECONDS)!!.method)
            }
        }
        withServer(status = 404, headers = mapOf("Server" to "Remo/1.0.79")) { client, requests ->
            val result = client.diagnose()
            assertEquals(RemoLocalDiagnosticStatus.REACHABLE_NO_SIGNAL, result.status)
            assertTrue(result.connected)
            assertEquals(404, result.httpStatus)
            assertEquals("GET", requests.poll(1, TimeUnit.SECONDS)!!.method)
            assertNull(requests.poll(30, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun diagnosticDoesNotMistakeGenericEmptyOrHtmlServersForRemoAndKeepsInvalidBufferedSignalsDistinct() {
        listOf(200, 404).forEach { status ->
            listOf("", "{}", "<html>not Remo</html>").forEach { body ->
                withServer(status = status, body = body) { client, requests ->
                    assertThrows(RemoException::class.java) { client.diagnose() }
                    assertEquals("GET", requests.poll(1, TimeUnit.SECONDS)!!.method)
                    assertNull(requests.poll(30, TimeUnit.MILLISECONDS))
                }
            }
        }
        withServer(body = """{"format":"us","freq":24,"data":[60,750,192,436,105,420,110,10657,80]}""",
            headers = mapOf("Server" to "Remo/1.0.79", "Content-Type" to "application/json")) { client, requests ->
            val result = client.diagnose()
            assertEquals(RemoLocalDiagnosticStatus.REACHABLE_INVALID_SIGNAL, result.status)
            assertTrue(result.connected)
            assertEquals(200, result.httpStatus)
            assertTrue(result.message.contains("登録済みボタンを検査した結果ではありません"))
            assertFalse(result.message.contains("再学習が必要"))
            assertEquals("GET", requests.poll(1, TimeUnit.SECONDS)!!.method)
            assertNull(requests.poll(30, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun emptyBufferedSignalIsReturnedAsNull() {
        listOf("", " \n", "null", "{}", "{ \n }").forEach { body ->
            withServer(body = body) { client, _ -> assertNull(client.receive()) }
        }
    }

    @Test
    fun invalidResponseIsDistinguishedFromNetworkFailure() {
        listOf("<html>not Remo</html>", "[]", "{} trailing", "{\"data\":[]}").forEach { body ->
            withServer(body = body) { client, _ ->
                val error = assertThrows(RemoException::class.java) { client.receive() }
                assertEquals(RemoErrorKind.INVALID_RESPONSE, error.kind)
            }
        }
    }

    @Test
    fun invalidSignalRetainsExactHttpResponseAndSpecificParseDiagnosis() {
        val cases = listOf(
            Triple("{\"freq\":38,\"data\":[560]}", RemoSignalParseError.MISSING_FIELD, "format"),
            Triple("{\"format\":\"us\",\"data\":[560]}", RemoSignalParseError.MISSING_FIELD, "freq"),
            Triple("{\"format\":\"us\",\"freq\":38}", RemoSignalParseError.MISSING_FIELD, "data"),
            Triple("{\"format\":\"us\",\"freq\":38,\"data\":[560,", RemoSignalParseError.MALFORMED_JSON, null),
            Triple("[]", RemoSignalParseError.INVALID_ROOT, null),
            Triple("{\"format\":\"us\",\"freq\":\"38\",\"data\":[560]}", RemoSignalParseError.INVALID_FIELD, "freq"),
        )
        cases.forEach { (json, kind, field) ->
            val body = " \r\n$json\n "
            val responses = mutableListOf<RemoHttpResponse>()
            withServer(
                body = body,
                headers = mapOf("Content-Type" to "application/json; charset=utf-8", "Server" to "Remo/1.0.79"),
                onResponse = { responses.add(it) },
            ) { client, _ ->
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
    fun nonJsonResponseRetainsContentTypeAndBodyForDiagnosis() {
        val body = "\r\n<html><body>Nature Remo の応答ではありません</body></html>\n"
        withServer(body = body, headers = mapOf("Content-Type" to "text/html")) { client, _ ->
            val error = assertThrows(RemoException::class.java) { client.receive() }
            assertEquals(RemoErrorKind.INVALID_RESPONSE, error.kind)
            assertEquals(
                RemoHttpResponse("GET", 200, "text/html", null, body, contentLength = body.toByteArray(Charsets.UTF_8).size.toLong()),
                error.response,
            )
        }
    }

    @Test
    fun httpErrorsPreserveStatus() {
        listOf(503, 404).forEach { status ->
            val body = " \nRemo could not return the buffered signal\n"
            val responses = mutableListOf<RemoHttpResponse>()
            withServer(
                status = status,
                body = body,
                headers = mapOf("Content-Type" to "text/plain", "Server" to "Remo/1.0.79-gbbcb0e8"),
                onResponse = { responses.add(it) },
            ) { client, _ ->
                val error = assertThrows(RemoException::class.java) { client.receive() }
                assertEquals(RemoErrorKind.HTTP, error.kind)
                assertEquals(status, error.httpStatus)
                assertTrue(error.message!!.contains(status.toString()))
                val expectedResponse = RemoHttpResponse(
                    "GET", status, "text/plain", "Remo/1.0.79-gbbcb0e8", body,
                    contentLength = body.toByteArray(Charsets.UTF_8).size.toLong(),
                )
                assertEquals(expectedResponse, error.response)
                assertEquals(listOf(expectedResponse), responses)
            }
        }
    }

    @Test
    fun doesNotFollowRedirects() {
        withServer(status = 302, headers = mapOf("Location" to "http://127.0.0.1:1/messages")) { client, _ ->
            val error = assertThrows(RemoException::class.java) { client.receive() }
            assertEquals(RemoErrorKind.HTTP, error.kind)
            assertEquals(302, error.httpStatus)
        }
    }

    @Test
    fun boundsBothFixedLengthAndChunkedResponses() {
        listOf(false, true).forEach { chunked ->
            withServer(body = "x".repeat(RemoLocalClient.MAX_RESPONSE_BYTES + 1), chunked = chunked) { client, _ ->
                val error = assertThrows(RemoException::class.java) { client.receive() }
                assertEquals(RemoErrorKind.RESPONSE_TOO_LARGE, error.kind)
            }
        }
    }

    @Test
    fun reportsConnectionFailure() {
        val unusedPort = ServerSocket(0).use { it.localPort }
        val error = assertThrows(RemoException::class.java) { RemoLocalClient("127.0.0.1:$unusedPort").receive() }
        assertEquals(RemoErrorKind.CONNECTION, error.kind)
    }

    @Test
    fun reportsReadTimeoutSeparatelyFromConnectionFailure() {
        withServer(delayResponseMillis = RemoLocalClient.TIMEOUT_MS + 300L) { client, _ ->
            val error = assertThrows(RemoException::class.java) { client.receive() }
            assertEquals(RemoErrorKind.TIMEOUT, error.kind)
        }
    }

    @Test fun transportTraceDistinguishesConnectionFailureFromACommandWrittenWithNoReply() {
        val port = ServerSocket(0).use { it.localPort }
        val connecting = RemoTransportTrace()
        assertThrows(RemoException::class.java) { RemoLocalClient("127.0.0.1:$port").send(signal, 0, connecting) }
        val failed = connecting.snapshot()
        assertEquals("connect", failed.failureStage)
        assertEquals(1, failed.connectionAttempts)
        assertFalse(failed.writeAttempted)
        assertFalse(failed.writeCompleted)
        assertNull(failed.responseStatus)

        withServer(disconnectAfterRequest = true) { client, requests ->
            val sending = RemoTransportTrace()
            assertThrows(RemoException::class.java) { client.send(signal, 0, sending) }
            val observed = sending.snapshot()
            assertEquals("response_headers", observed.failureStage)
            assertTrue(observed.writeCompleted)
            assertNull(observed.responseStatus)
            assertEquals(signal, RemoSignal.parse(requests.poll(1, TimeUnit.SECONDS)!!.body))
            assertNull("Tracing must never replay a possibly executed command", requests.poll(150, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun transportTraceTimesTheActualWriteAndSuccessfulReply() {
        withServer(body = "{}", delayResponseMillis = 120) { client, requests ->
            val trace = RemoTransportTrace()
            client.send(signal, 0, trace)
            val observed = trace.snapshot()
            assertEquals(1, observed.connectionAttempts)
            assertTrue(observed.writeCompleted)
            assertEquals(200, observed.responseStatus)
            assertNull(observed.failureStage)
            val t = observed.timingsMs
            assertTrue(t.getValue("connect_end") >= t.getValue("connect_start"))
            assertTrue(t.getValue("response_headers_end") - t.getValue("socket_write_end") >= 80)
            assertTrue(t.getValue("response_body_end") >= t.getValue("response_headers_end"))
            assertTrue(observed.requestBytes!! > signal.toJson().toByteArray().size)
            assertEquals(signal, RemoSignal.parse(requests.poll(1, TimeUnit.SECONDS)!!.body))
            assertNull(requests.poll(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun transportTraceSeparatesWaitingForHeadersFromWaitingForAnIncompleteBody() {
        withServer(delayResponseMillis = RemoLocalClient.TIMEOUT_MS + 300L) { client, requests ->
            val trace = RemoTransportTrace()
            assertEquals(RemoErrorKind.TIMEOUT, assertThrows(RemoException::class.java) { client.send(signal, 0, trace) }.kind)
            val observed = trace.snapshot()
            assertEquals("response_headers", observed.failureStage)
            assertTrue(observed.writeCompleted)
            assertNull(observed.responseStatus)
            assertTrue(observed.timingsMs.getValue("call_failed") - observed.timingsMs.getValue("socket_write_end") >= 4_500)
            assertEquals("POST", requests.poll(1, TimeUnit.SECONDS)!!.method)
            assertNull(requests.poll(100, TimeUnit.MILLISECONDS))
        }
        withServer(body = "{}", delayBodyMillis = RemoLocalClient.TIMEOUT_MS + 300L) { client, requests ->
            val trace = RemoTransportTrace()
            assertEquals(RemoErrorKind.TIMEOUT, assertThrows(RemoException::class.java) { client.send(signal, 0, trace) }.kind)
            val observed = trace.snapshot()
            assertEquals("response_body", observed.failureStage)
            assertTrue(observed.writeCompleted)
            assertEquals(200, observed.responseStatus)
            assertEquals("POST", requests.poll(1, TimeUnit.SECONDS)!!.method)
            assertNull(requests.poll(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun acceptsHostAndHttpOriginButRejectsUnsupportedOrAmbiguousInputs() {
        assertEquals("http://192.168.1.20/messages", RemoLocalClient("192.168.1.20").endpoint)
        assertEquals("http://127.0.0.1:18765/messages", RemoLocalClient("１２７．０．０．１：１８７６５").endpoint)
        assertEquals("http://192.168.1.20/messages", RemoLocalClient("　１９２．１６８．１．２０　").endpoint)
        assertEquals("http://remo.local/messages", RemoLocalClient(" remo.local ").endpoint)
        assertEquals("http://remo.local:8080/messages", RemoLocalClient("http://remo.local:8080/").endpoint)
        assertEquals("http://[::1]:8080/messages", RemoLocalClient("http://[::1]:8080").endpoint)
        listOf(
            "", "https://remo.local", "ftp://remo.local", "http://user:secret@remo.local",
            "http://remo.local/messages", "remo.local?x=1", "remo.local#fragment", "http://remo.local:",
            "remo.local:0", "remo.local:65536", "remo.local:abc", "remo. local", "http://remo.local\n/evil",
        ).forEach { host ->
            assertThrows("Must reject $host", IllegalArgumentException::class.java) { RemoLocalClient(host) }
        }
    }

    private fun withServer(
        status: Int = 200,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
        chunked: Boolean = false,
        legacyHttp10: Boolean = false,
        disconnectAfterRequest: Boolean = false,
        delayResponseMillis: Long = 0,
        delayBodyMillis: Long = 0,
        onResponse: ((RemoHttpResponse) -> Unit)? = null,
        action: (RemoLocalClient, LinkedBlockingQueue<Request>) -> Unit,
    ) {
        val requests = LinkedBlockingQueue<Request>()
        val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        val serverFailure = AtomicReference<Throwable?>()
        val serverThread = Thread({
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 2_000
                        requests.put(readRequest(socket.getInputStream()))
                        if (disconnectAfterRequest) return@use
                        if (delayResponseMillis > 0) Thread.sleep(delayResponseMillis)
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val responseHeaders = buildString {
                            append("HTTP/1.${if (legacyHttp10) 0 else 1} $status Test\r\nConnection: close\r\n")
                            if (chunked) append("Transfer-Encoding: chunked\r\n")
                            else if (!legacyHttp10) append("Content-Length: ${bytes.size}\r\n")
                            headers.forEach { (name, value) -> append("$name: $value\r\n") }
                            append("\r\n")
                        }
                        socket.getOutputStream().use { output ->
                            output.write(responseHeaders.toByteArray(Charsets.ISO_8859_1))
                            if (delayBodyMillis > 0) { output.flush(); Thread.sleep(delayBodyMillis) }
                            if (chunked && bytes.isNotEmpty()) {
                                output.write("${bytes.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                                output.write(bytes)
                                output.write("\r\n".toByteArray(Charsets.US_ASCII))
                            } else if (!chunked) {
                                output.write(bytes)
                            }
                            if (chunked) output.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            output.flush()
                        }
                    }
                } catch (expected: IOException) {
                    // Size-limit and timeout tests deliberately disconnect before the response ends.
                } catch (expected: InterruptedException) {
                    break
                } catch (error: Throwable) {
                    serverFailure.set(error)
                    break
                }
            }
        }, "remo-local-api-test").apply { isDaemon = true; start() }
        try {
            action(RemoLocalClient("127.0.0.1:${server.localPort}", onResponse), requests)
            assertNull("Mock HTTP server failed", serverFailure.get())
        } finally {
            server.close()
            serverThread.interrupt()
            serverThread.join(1_000)
        }
    }

    private fun readRequest(input: InputStream): Request {
        val requestLine = readHttpLine(input).split(' ', limit = 3)
        require(requestLine.size == 3) { "Invalid mock HTTP request line" }
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readHttpLine(input)
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            require(separator > 0) { "Invalid mock HTTP header" }
            headers[line.substring(0, separator)] = line.substring(separator + 1).trim()
        }
        val length = headers.entries.firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
            ?.value?.toInt() ?: 0
        require(length in 0..RemoLocalClient.MAX_RESPONSE_BYTES) { "Unexpected mock HTTP request size" }
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(bytes, offset, length - offset)
            require(count > 0) { "Truncated mock HTTP request" }
            offset += count
        }
        return Request(requestLine[0], requestLine[1], headers, String(bytes, Charsets.UTF_8))
    }

    private fun readHttpLine(input: InputStream): String {
        val result = StringBuilder()
        while (true) {
            val next = input.read()
            require(next != -1 && result.length < 8192) { "Incomplete or excessive mock HTTP header" }
            if (next == '\n'.code) return result.toString().removeSuffix("\r")
            result.append(next.toChar())
        }
    }

    private data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String) {
        fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }
}
