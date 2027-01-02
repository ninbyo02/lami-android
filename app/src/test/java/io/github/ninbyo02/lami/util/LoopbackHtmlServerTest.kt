package io.github.ninbyo02.lami.util

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LoopbackHtmlServerTest {
    private data class Response(val status: Int, val headers: Map<String, String>, val body: String)

    private fun requestText(method: String, path: String, host: String, origin: String? = null) = buildString {
        append("$method $path HTTP/1.1\r\nHost: $host\r\n")
        origin?.let { append("Origin: $it\r\n") }
        append("Connection: close\r\n\r\n")
    }

    private fun request(
        server: LoopbackHtmlServer,
        method: String = "GET",
        path: String = URI(server.url).rawPath,
        host: String = URI(server.url).rawAuthority,
        origin: String? = null,
    ): Response = Socket("127.0.0.1", server.port).use { socket ->
        socket.soTimeout = 3_000
        socket.getOutputStream().write(requestText(method, path, host, origin).toByteArray(Charsets.US_ASCII))
        parseResponse(socket.getInputStream().readBytes())
    }

    private fun parseResponse(bytes: ByteArray): Response {
        val parts = bytes.toString(Charsets.UTF_8).split("\r\n\r\n", limit = 2)
        val lines = parts[0].split("\r\n")
        val headers = lines.drop(1).associate {
            it.substringBefore(":") to it.substringAfter(":").trim()
        }
        return Response(lines.first().split(' ')[1].toInt(), headers, parts[1])
    }

    @Test
    fun servesExactUtf8SourceOnlyAtAnUnguessableRegisteredUrl() {
        val source = "<html><script>const separator='\\n';</script>傾き</html>"
        LoopbackHtmlServer(source).use { server ->
            assertTrue(
                server.url,
                server.url.matches(Regex("http://lami-[0-9a-f]{48}\\.localhost:[0-9]+/play/[0-9a-f]{48}/index\\.html")),
            )
            val response = request(server)
            assertEquals(200, response.status)
            assertEquals(source, response.body)
            assertEquals("no-store", response.headers["Cache-Control"])
            for (path in listOf("/", "/files/datastore/ollama_settings.preferences_pb", "/play/../index.html")) {
                assertEquals(404, request(server, path = path).status)
            }
        }
    }

    @Test
    fun separateSessionsCannotServeEachOthersPagesOrShareAnOrigin() {
        LoopbackHtmlServer("<html>first</html>").use { first ->
            LoopbackHtmlServer("<html>second</html>").use { second ->
                val firstUri = URI(first.url)
                val secondUri = URI(second.url)
                assertNotEquals(firstUri.host, secondUri.host)
                assertNotEquals(first.port, second.port)
                assertEquals("<html>first</html>", request(first).body)
                assertEquals("<html>second</html>", request(second).body)
                assertEquals(404, request(second, path = firstUri.rawPath).status)
                assertEquals(403, request(second, host = firstUri.rawAuthority).status)
                assertEquals(403, request(second, origin = "http://${firstUri.rawAuthority}").status)
            }
        }
    }

    @Test
    fun deniesExternalResourcesConnectionsAndDevicePermissionsByDefault() {
        LoopbackHtmlServer("<html>offline</html>").use { server ->
            val headers = request(server).headers
            val csp = headers.getValue("Content-Security-Policy").split("; ")
            for (directive in listOf(
                "default-src 'none'", "connect-src 'none'", "form-action 'none'",
                "worker-src 'none'", "frame-src 'none'", "object-src 'none'", "base-uri 'none'",
                "frame-ancestors 'none'", "sandbox allow-scripts", "script-src 'unsafe-inline'",
                "style-src 'unsafe-inline'", "img-src data: blob:",
            )) {
                assertTrue(directive, directive in csp)
            }
            assertEquals("(\"${server.url}\")", headers["Connection-Allowlist"])
            assertEquals("no-referrer", headers["Referrer-Policy"])
            assertEquals("off", headers["X-DNS-Prefetch-Control"])
            val permissions = headers.getValue("Permissions-Policy").split(", ")
            for (feature in listOf(
                "accelerometer", "gyroscope", "magnetometer", "ambient-light-sensor",
                "camera", "microphone", "geolocation", "display-capture", "usb", "bluetooth",
            )) {
                assertTrue(feature, "$feature=()" in permissions)
            }
        }
    }

    @Test
    fun motionSensorOptInDoesNotRelaxStorageOrNetworkRestrictions() {
        LoopbackHtmlServer("<html>default</html>").use { default ->
            val defaultHeaders = request(default).headers
            LoopbackHtmlServer("<html>motion</html>", allowMotionSensors = true).use { motion ->
                val motionHeaders = request(motion).headers
                val expectedPermissions = defaultHeaders.getValue("Permissions-Policy")
                    .replace("accelerometer=()", "accelerometer=*")
                    .replace("gyroscope=()", "gyroscope=*")
                    .replace("magnetometer=()", "magnetometer=*")
                assertEquals(expectedPermissions, motionHeaders["Permissions-Policy"])
                assertEquals(defaultHeaders["Content-Security-Policy"], motionHeaders["Content-Security-Policy"])
                assertEquals("(\"${motion.url}\")", motionHeaders["Connection-Allowlist"])
            }
        }
    }

    @Test
    fun rejectsForeignOriginsHostsAndWriteRequests() {
        LoopbackHtmlServer("<html>game</html>").use { server ->
            assertEquals(403, request(server, host = "remote.example:${server.port}").status)
            assertEquals(403, request(server, origin = "https://remote.example").status)
            assertEquals(403, request(server, origin = "null").status)
            assertEquals(405, request(server, method = "POST").status)
        }
    }

    @Test
    fun closeAlsoDisconnectsIncompleteRequestsAndHeadDoesNotSendTheHtmlBody() {
        val server = LoopbackHtmlServer("<html>whole source</html>")
        val head = request(server, method = "HEAD")
        assertEquals(200, head.status)
        assertEquals("", head.body)
        Socket("127.0.0.1", server.port).use { socket ->
            socket.soTimeout = 1_000
            socket.getOutputStream().write("GET /".toByteArray())
            server.close()
            assertTrue(runCatching { socket.getInputStream().read() == -1 }.getOrDefault(true))
        }
        server.close()
    }

    @Test
    fun headerDeadlineReleasesWorkersWaitingForTheRestOfTheHeaders() {
        assertWorkersRecoverAfterDeadline(StalledPhase.HEADER)
    }

    @Test
    fun responseDeadlineReleasesWorkersWaitingForAWrite() {
        assertWorkersRecoverAfterDeadline(StalledPhase.RESPONSE)
    }

    private fun assertWorkersRecoverAfterDeadline(phase: StalledPhase) {
        val listener = InMemoryListener()
        val html = "<html>worker recovered</html>"
        LoopbackHtmlServer(html, openListener = { listener }).use { server ->
            val url = URI(server.url)
            val request = requestText("GET", url.rawPath, url.rawAuthority)
            val stalledRequest = if (phase == StalledPhase.HEADER) request.removeSuffix("\r\n") else request
            val stalledClients = List(3) { InMemoryClient(stalledRequest, phase) }
            listener.connections.addAll(stalledClients)
            stalledClients.forEach {
                assertTrue("Worker entered $phase I/O", it.blocked.await(5, TimeUnit.SECONDS))
            }
            stalledClients.forEach {
                assertTrue("Deadline closed the socket during $phase I/O", it.disconnected.await(5, TimeUnit.SECONDS))
            }

            val healthyClient = InMemoryClient(request)
            listener.connections.add(healthyClient)
            assertTrue("Worker served a fresh request", healthyClient.disconnected.await(5, TimeUnit.SECONDS))
            val response = parseResponse(healthyClient.response.toByteArray())
            assertEquals(200, response.status)
            assertEquals(html, response.body)
        }
    }

    private enum class StalledPhase { HEADER, RESPONSE }

    private class InMemoryListener : ServerSocket() {
        val connections = LinkedBlockingQueue<Socket>()
        private val endOfAccept = Socket()

        override fun getLocalPort() = 51_234

        override fun accept(): Socket {
            val client = connections.take()
            if (client === endOfAccept) throw SocketException("Listener closed")
            return client
        }

        override fun close() {
            super.close()
            connections.add(endOfAccept)
        }
    }

    private class InMemoryClient(request: String, private val stalledPhase: StalledPhase? = null) : Socket() {
        val blocked = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val response = ByteArrayOutputStream()
        private val requestBytes = request.byteInputStream(Charsets.US_ASCII)

        override fun getInputStream(): InputStream = object : InputStream() {
            override fun read(): Int {
                val next = requestBytes.read()
                if (next == -1 && stalledPhase == StalledPhase.HEADER) waitForClose()
                return next
            }
        }

        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(value: Int) {
                if (stalledPhase == StalledPhase.RESPONSE) waitForClose()
                response.write(value)
            }
        }

        private fun waitForClose(): Nothing {
            blocked.countDown()
            disconnected.await()
            throw SocketException("Connection closed")
        }

        override fun close() {
            super.close()
            disconnected.countDown()
        }
    }
}
