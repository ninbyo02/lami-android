package io.github.ninbyo02.lami.infrared

import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** All writes are to a loopback socket; these tests never contact a television. */
class SonyTvTextClientTest {
    @Test
    fun supportCheckOnlyInspectsAdvertisedVersionOneMethodsAndSendsPskToTheFixedOrigin() {
        withServer(response = { request ->
            Reply("""{"results":[["getApplicationList",[],[],"1.0"],["setTextForm",["string"],["int"],"1.0"]],"id":${request.id}}""")
        }) { client, requests ->
            repeat(2) { client.checkTextInputSupport() }
            val seen = List(2) { requests.poll(1, TimeUnit.SECONDS)!! }
            assertEquals(listOf(1, 2), seen.map { it.id })
            seen.forEach { request ->
                assertEquals("POST", request.method)
                assertEquals("/sony/appControl", request.path)
                assertEquals("private-test-key", request.header("X-Auth-PSK"))
                assertEquals("application/json; charset=utf-8", request.header("Content-Type"))
                assertNull(request.header("Expect"))
                assertEquals("getMethodTypes", request.json.getString("method"))
                assertEquals("1.0", request.json.getString("version"))
                assertEquals(listOf("1.0"), List(request.json.getJSONArray("params").length()) { request.json.getJSONArray("params").getString(it) })
            }
            assertEquals(0, requests.size)
        }
    }

    @Test
    fun explicitTextWritePreservesUtf8AndQuotesAndDoesNotRetryOrSubmitAnEnterKey() {
        val text = "東京の天気\n\"晴れ\" 🌤️"
        withServer { client, requests ->
            client.sendText(text)
            val request = requests.poll(1, TimeUnit.SECONDS)!!
            assertEquals("setTextForm", request.json.getString("method"))
            assertEquals(text, request.json.getJSONArray("params").getString(0))
            assertEquals(1, request.json.getJSONArray("params").length())
            assertEquals(request.body.toByteArray(Charsets.UTF_8).size.toString(), request.header("Content-Length"))
            assertEquals(0, requests.size)
        }
    }

    @Test
    fun absentOrWrongVersionTextApiIsDifferentFromMalformedMethodLists() {
        listOf(
            "[]", "[[\"setTextForm\",[\"string\"],[\"int\"],\"1.1\"]]",
            "[[\"otherMethod\",[],[],\"1.0\"]]",
        ).forEach { methods ->
            withServer(response = { Reply("""{"results":$methods,"id":${it.id}}""") }) { client, _ ->
                assertEquals(SonyTvTextErrorKind.UNSUPPORTED, assertThrows(SonyTvTextException::class.java) {
                    client.checkTextInputSupport()
                }.kind)
            }
        }
        listOf(
            """{"results":["setTextForm"],"id":1}""",
            """{"results":[["setTextForm",[],[]]],"id":1}""",
            """{"results":[],"result":[],"id":1}""",
        ).forEach { body ->
            withServer(response = { Reply(body) }) { client, _ ->
                assertEquals(SonyTvTextErrorKind.INVALID_RESPONSE, assertThrows(SonyTvTextException::class.java) {
                    client.checkTextInputSupport()
                }.kind)
            }
        }
    }

    @Test
    fun authenticationAndKeyboardErrorsDoNotEchoSecretsOrInputText() {
        val secretText = "private speech that must not appear in exceptions"
        val cases = listOf(
            Reply("private-test-key $secretText", 401) to SonyTvTextErrorKind.AUTHENTICATION,
            Reply("private-test-key $secretText", 403) to SonyTvTextErrorKind.AUTHENTICATION,
            Reply("""{"error":[7,"$secretText private-test-key"],"id":1}""") to SonyTvTextErrorKind.KEYBOARD_INACTIVE,
            Reply("""{"error":[12,"$secretText"],"id":1}""") to SonyTvTextErrorKind.UNSUPPORTED,
            Reply("""{"error":[15,"$secretText"],"id":1}""") to SonyTvTextErrorKind.UNSUPPORTED,
            Reply("private-test-key $secretText", 500) to SonyTvTextErrorKind.HTTP,
        )
        cases.forEach { (reply, expected) ->
            withServer(response = { reply }) { client, requests ->
                val error = assertThrows(SonyTvTextException::class.java) { client.sendText(secretText) }
                assertEquals(expected, error.kind)
                assertFalse(error.toString().contains(secretText))
                assertFalse(error.toString().contains("private-test-key"))
                assertNull(error.cause)
                assertEquals(1, requests.size)
            }
        }
    }

    @Test
    fun wrongResponseIdsUnknownJsonAndNonZeroOrMissingSuccessAreRejected() {
        listOf(
            """{"result":[0],"id":2}""",
            """{"result":[0],"id":"1"}""",
            """{"result":[],"id":1}""",
            """{"result":[1],"id":1}""",
            """{"result":[false],"id":1}""",
            """{"result":[0],"id":1} trailing""",
            """{"error":[7],"id":1}""",
            "<html>not Sony</html>",
        ).forEach { body ->
            withServer(response = { Reply(body) }) { client, _ ->
                assertEquals(SonyTvTextErrorKind.INVALID_RESPONSE, assertThrows(SonyTvTextException::class.java) {
                    client.sendText("a")
                }.kind)
            }
        }
    }

    @Test
    fun redirectsAreNotFollowedAndBothLengthAndStreamingResponsesAreBounded() {
        withServer(response = { Reply("", 302, mapOf("Location" to "http://127.0.0.1:1/stolen")) }) { client, requests ->
            val error = assertThrows(SonyTvTextException::class.java) { client.sendText("a") }
            assertEquals(SonyTvTextErrorKind.HTTP, error.kind)
            assertEquals(302, error.httpStatus)
            assertEquals(1, requests.size)
        }
        listOf(false, true).forEach { chunked ->
            withServer(response = { Reply("x".repeat(SonyTvTextClient.MAX_RESPONSE_BYTES + 1), chunked = chunked) }) { client, _ ->
                assertEquals(SonyTvTextErrorKind.RESPONSE_TOO_LARGE, assertThrows(SonyTvTextException::class.java) {
                    client.sendText("a")
                }.kind)
            }
        }
    }

    @Test
    fun networkAndTimeoutErrorsAreClearAndDoNotRetry() {
        val unusedPort = ServerSocket(0).use { it.localPort }
        val error = assertThrows(SonyTvTextException::class.java) {
            SonyTvTextClient(SonyTvConnection("127.0.0.1:$unusedPort", ""), 200, 100).sendText("a")
        }
        assertEquals(SonyTvTextErrorKind.CONNECTION, error.kind)
        withServer(response = { Thread.sleep(250); Reply("""{"result":[0],"id":1}""") }, readTimeoutMillis = 50) { client, requests ->
            assertEquals(SonyTvTextErrorKind.TIMEOUT, assertThrows(SonyTvTextException::class.java) {
                client.sendText("a")
            }.kind)
            assertEquals(1, requests.size)
        }
    }

    @Test
    fun originAndHeaderValidationPreventsAmbiguousAddressesAndCredentialInjection() {
        assertEquals("http://tv.local/sony/appControl", SonyTvTextClient(SonyTvConnection("tv.local", "")).endpoint)
        assertEquals("https://tv.local:8443/sony/appControl", SonyTvTextClient(SonyTvConnection("https://tv.local:8443/", "x")).endpoint)
        assertEquals("http://127.0.0.1:1234/sony/appControl", SonyTvTextClient(SonyTvConnection("１２７．０．０．１：１２３４", "")).endpoint)
        assertEquals("http://[::1]:1234/sony/appControl", SonyTvTextClient(SonyTvConnection("http://[::1]:1234", "")).endpoint)
        listOf("", "ftp://tv.local", "http://user:key@tv.local", "tv.local/path", "tv.local?q=1",
            "tv.local#part", "http://tv.local:", "tv.local:0", "tv.local:65536", "//http://tv.local",
            "tv.local\n/evil").forEach { host ->
            assertThrows(IllegalArgumentException::class.java) { SonyTvConnection(host, "") }
        }
        listOf("x\r\nX-Stolen: yes", "日本語", "x".repeat(257)).forEach { secret ->
            val error = assertThrows(IllegalArgumentException::class.java) { SonyTvConnection("tv.local", secret) }
            assertFalse(error.message.orEmpty().contains(secret))
        }
        assertFalse(SonyTvConnection("tv.local", "hidden-key").toString().contains("hidden-key"))
        val client = SonyTvTextClient(SonyTvConnection("tv.local", ""))
        assertThrows(IllegalArgumentException::class.java) { client.sendText(" ") }
        assertThrows(IllegalArgumentException::class.java) { client.sendText("あ".repeat(SonyTvTextClient.MAX_TEXT_BYTES)) }
    }

    private fun withServer(
        response: (Request) -> Reply = { Reply("""{"result":[0],"id":${it.id}}""") },
        readTimeoutMillis: Int = 1_000,
        action: (SonyTvTextClient, LinkedBlockingQueue<Request>) -> Unit,
    ) {
        val requests = LinkedBlockingQueue<Request>()
        val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        val failure = AtomicReference<Throwable?>()
        val thread = Thread({
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 2_000
                        val request = readRequest(socket.getInputStream())
                        requests.put(request)
                        val reply = response(request)
                        val bytes = reply.body.toByteArray(Charsets.UTF_8)
                        val headers = buildString {
                            append("HTTP/1.1 ${reply.status} Test\r\nConnection: close\r\n")
                            if (reply.chunked) append("Transfer-Encoding: chunked\r\n")
                            else append("Content-Length: ${bytes.size}\r\n")
                            reply.headers.forEach { (key, value) -> append("$key: $value\r\n") }
                            append("\r\n")
                        }
                        socket.getOutputStream().use { output ->
                            output.write(headers.toByteArray(Charsets.ISO_8859_1))
                            if (reply.chunked) {
                                output.write("${bytes.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                                output.write(bytes)
                                output.write("\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            } else output.write(bytes)
                        }
                    }
                } catch (_: IOException) {
                    // Deliberate timeout/size-limit exits can close the client before the reply.
                } catch (_: InterruptedException) {
                    break
                } catch (error: Throwable) { failure.set(error); break }
            }
        }, "sony-text-loopback-test").apply { isDaemon = true; start() }
        try {
            action(SonyTvTextClient(SonyTvConnection("127.0.0.1:${server.localPort}", "private-test-key"), 500, readTimeoutMillis), requests)
            assertNull("Loopback HTTP fixture failed", failure.get())
        } finally {
            server.close()
            thread.interrupt()
            thread.join(1_000)
        }
    }

    private fun readRequest(input: InputStream): Request {
        val line = readLine(input).split(' ', limit = 3)
        require(line.size == 3)
        val headers = mutableMapOf<String, String>()
        while (true) {
            val value = readLine(input)
            if (value.isEmpty()) break
            val colon = value.indexOf(':')
            require(colon > 0)
            headers[value.substring(0, colon)] = value.substring(colon + 1).trim()
        }
        val size = headers.entries.first { it.key.equals("Content-Length", true) }.value.toInt()
        require(size in 0..(SonyTvTextClient.MAX_TEXT_BYTES * 2))
        val bytes = ByteArray(size)
        var count = 0
        while (count < size) {
            val read = input.read(bytes, count, size - count)
            require(read > 0)
            count += read
        }
        return Request(line[0], line[1], headers, bytes.toString(Charsets.UTF_8))
    }

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (true) {
            val char = input.read()
            require(char >= 0 && line.length < 8192)
            if (char == '\n'.code) return line.toString().removeSuffix("\r")
            line.append(char.toChar())
        }
    }

    private data class Reply(val body: String, val status: Int = 200,
        val headers: Map<String, String> = emptyMap(), val chunked: Boolean = false)
    private data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String) {
        val json: JSONObject get() = JSONObject(body)
        val id: Int get() = json.getInt("id")
        fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value
    }
}
