package io.github.ninbyo02.lami.util

import com.google.gson.JsonParser
import io.github.ninbyo02.lami.game.HtmlGameSession
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Serves registered HTML; an isolated opt-in instance may expose only the game session protocol. */
internal class LoopbackHtmlServer(
    preferredPort: Int = 0,
    private val game: HtmlGameSession? = null,
    private val gameSdk: String = "",
) : Closeable {
    private val socket = ServerSocket().apply {
        reuseAddress = true
        try { bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), preferredPort), 8) }
        catch (error: Exception) {
            close()
            throw error
        }
    }
    val port: Int get() = socket.localPort
    private val pages = LinkedHashMap<String, ByteArray>()
    private val random = SecureRandom()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(3, 3, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8),
        { task -> Thread(task, "lami-html-request").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    private val accepting = thread(name = "lami-html-listener", isDaemon = true) {
        while (!socket.isClosed) {
            val client = try { socket.accept() } catch (_: Exception) { break }
            clients.add(client)
            try { workers.execute { try { client.use { handle(it) } } finally { clients.remove(client) } } }
            catch (_: Exception) { clients.remove(client); client.close() }
        }
    }

    fun register(html: String): String {
        val bytes = html.toByteArray(Charsets.UTF_8)
        require(bytes.isNotEmpty() && bytes.size <= 2 * 1024 * 1024) { "HTMLが大きすぎるため、保存したファイルから開いてください。" }
        val token = ByteArray(24).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val path = "/play/$token/index.html"
        synchronized(pages) {
            check(game == null || pages.isEmpty()) { "One HTML page per game server" }
            pages[path] = bytes
            while (pages.size > 8) pages.remove(pages.keys.first())
        }
        return "http://127.0.0.1:$port$path"
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 3_000
            val bytes = ByteArrayOutputStream()
            var end = 0L
            val input = client.getInputStream()
            while (end != 0x0d0a0d0aL) {
                if (bytes.size() >= 8_192) { reply(client, 431, "Request headers too large"); return }
                val next = input.read()
                if (next < 0) return
                bytes.write(next)
                end = ((end shl 8) or next.toLong()) and 0xffffffffL
            }
            val lines = bytes.toString("ISO-8859-1").split("\r\n")
            val request = lines.first().split(' ')
            if (request.size != 3 || request[2] !in listOf("HTTP/1.0", "HTTP/1.1")) { reply(client, 400, "Bad request"); return }
            val headers = lines.drop(1).filter { ':' in it }.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            if (headers["host"] != "127.0.0.1:$port") { reply(client, 403, "Forbidden host"); return }
            val origin = headers["origin"]
            if (origin != null && origin != "http://127.0.0.1:$port") { reply(client, 403, "Forbidden origin"); return }
            val path = request[1].substringBefore('?')
            val gamePath = synchronized(pages) { if (game != null) pages.keys.singleOrNull()?.substringBeforeLast('/') else null }
            if (gamePath != null && path == "$gamePath/game-api") {
                if (request[0] != "POST") { reply(client, 405, "POST only"); return }
                if (origin != "http://127.0.0.1:$port" || headers["x-lami-game"] != "1" ||
                    headers["content-type"]?.substringBefore(';')?.trim() != "application/json" ||
                    headers.containsKey("transfer-encoding")) { reply(client, 403, "Forbidden"); return }
                val length = headers["content-length"]?.toIntOrNull()
                if (length == null || length !in 1..65_536) { reply(client, 413, "Invalid body length"); return }
                val body = ByteArray(length)
                var read = 0
                while (read < body.size) {
                    val count = input.read(body, read, body.size - read)
                    if (count < 0) return
                    read += count
                }
                try {
                    val response = game!!.browserRequest(JsonParser.parseString(body.toString(Charsets.UTF_8)).asJsonObject)
                    reply(client, 200, content = response.toString().toByteArray(Charsets.UTF_8), type = "application/json")
                } catch (_: Exception) { reply(client, 400, "Invalid game request") }
                return
            }
            if (request[0] !in listOf("GET", "HEAD")) { reply(client, 405, "GET and HEAD only"); return }
            if (gamePath != null && path == "$gamePath/lami-game.js") {
                reply(client, 200, content = gameSdk.toByteArray(Charsets.UTF_8), head = request[0] == "HEAD", type = "application/javascript")
                return
            }
            val content = synchronized(pages) { pages[path] }
            if (content == null) {
                reply(client, 404, "この実行ページは終了しました。LAMIからもう一度開いてください。")
                return
            }
            reply(client, 200, content = content, head = request[0] == "HEAD")
        } catch (_: Exception) {
            // A closed tab or incomplete request must not stop other sessions.
        }
    }

    private fun reply(client: Socket, status: Int, message: String = "", content: ByteArray = message.toByteArray(Charsets.UTF_8), head: Boolean = false, type: String = "text/html") {
        val reason = if (status == 200) "OK" else "Error"
        val headers = "HTTP/1.1 $status $reason\r\nContent-Type: ${if (status == 200) type else "text/plain"}; charset=utf-8\r\n" +
            "Content-Length: ${content.size}\r\nConnection: close\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
            "X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\n" +
            "Content-Security-Policy: frame-ancestors 'none'\r\n" +
            "Permissions-Policy: accelerometer=(self), gyroscope=(self), magnetometer=(self)\r\n\r\n"
        client.getOutputStream().apply {
            write(headers.toByteArray(Charsets.US_ASCII))
            if (!head) write(content)
            flush()
        }
    }

    override fun close() {
        game?.close()
        socket.close()
        clients.forEach { runCatching { it.close() } }
        clients.clear()
        workers.shutdownNow()
        synchronized(pages) { pages.clear() }
    }
}
