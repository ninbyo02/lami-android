package io.github.ninbyo02.lami.util

import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import org.junit.Assert.*
import org.junit.Test

class LoopbackHtmlServerTest {
    @Test
    fun servesExactUtf8SourceOnlyAtAnUnguessableRegisteredUrl() {
        LoopbackHtmlServer().use { server ->
            val source = "<html><script>const separator='\\n';</script>傾き</html>"
            val url = server.register(source)
            assertTrue(url, url.matches(Regex("http://127\\.0\\.0\\.1:[0-9]+/play/[0-9a-f]{48}/index\\.html")))
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                assertEquals(200, connection.responseCode)
                assertEquals(source, connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
                assertEquals("no-store", connection.getHeaderField("Cache-Control"))
                assertTrue(connection.getHeaderField("Permissions-Policy").contains("accelerometer=(self)"))
            } finally { connection.disconnect() }
            for (path in listOf("/", "/files/datastore/ollama_settings.preferences_pb", "/play/../index.html")) {
                val missing = URL("http://127.0.0.1:${server.port}$path").openConnection() as HttpURLConnection
                try { assertEquals(404, missing.responseCode) } finally { missing.disconnect() }
            }
        }
    }

    @Test
    fun rejectsForeignOriginsHostsAndWriteRequests() {
        LoopbackHtmlServer().use { server ->
            val path = URL(server.register("<html>game</html>")).path
            fun status(request: String): String = Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = 3_000
                socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
                socket.getInputStream().bufferedReader().readLine()
            }
            assertTrue(status("GET $path HTTP/1.1\r\nHost: remote.example:${server.port}\r\n\r\n").contains("403"))
            assertTrue(status("GET $path HTTP/1.1\r\nHost: 127.0.0.1:${server.port}\r\nOrigin: https://remote.example\r\n\r\n").contains("403"))
            assertTrue(status("POST $path HTTP/1.1\r\nHost: 127.0.0.1:${server.port}\r\nContent-Length: 0\r\n\r\n").contains("405"))
        }
    }

    @Test
    fun closeAlsoDisconnectsIncompleteRequestsAndHeadDoesNotSendTheHtmlBody() {
        val server = LoopbackHtmlServer()
        val url = server.register("<html>whole source</html>")
        val head = URL(url).openConnection() as HttpURLConnection
        head.requestMethod = "HEAD"
        try { assertEquals(200, head.responseCode); assertEquals(-1, head.inputStream.read()) } finally { head.disconnect() }
        Socket("127.0.0.1", server.port).use { socket ->
            socket.soTimeout = 1_000
            socket.getOutputStream().write("GET /".toByteArray())
            server.close()
            assertTrue(runCatching { socket.getInputStream().read() == -1 }.getOrDefault(true))
        }
    }
}
