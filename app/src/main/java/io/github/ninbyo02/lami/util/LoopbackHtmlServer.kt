package io.github.ninbyo02.lami.util

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Serves one HTML execution on its own loopback origin, with no application APIs. */
internal class LoopbackHtmlServer(
    html: String,
    allowMotionSensors: Boolean = false,
    openListener: () -> ServerSocket = ::openLoopbackListener,
) : Closeable {
    private val page = html.toByteArray(Charsets.UTF_8).also {
        require(it.isNotEmpty() && it.size <= 2 * 1024 * 1024) {
            "HTMLが大きすぎるため、保存したファイルから開いてください。"
        }
    }
    private val host = "lami-${randomToken()}.localhost"
    private val path = "/play/${randomToken()}/index.html"
    private val socket = openListener()
    val port: Int get() = socket.localPort
    private val authority = "$host:$port"
    private val origin = "http://$authority"
    val url = "$origin$path"
    // A sandboxed document has an opaque origin. The wildcard permits motion
    // sensors for that document only when enabled; nested network frames are blocked.
    private val motionPolicy = if (allowMotionSensors) "*" else "()"
    private val permissionsPolicy = "accelerometer=$motionPolicy, gyroscope=$motionPolicy, " +
        "magnetometer=$motionPolicy, ambient-light-sensor=(), camera=(), microphone=(), " +
        "geolocation=(), display-capture=(), bluetooth=(), usb=(), serial=(), hid=(), midi=(), " +
        "xr-spatial-tracking=(), clipboard-read=(), payment=()"
    private val closed = AtomicBoolean()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(3, 3, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8),
        { task -> Thread(task, "lami-html-request").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    private val deadlines = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "lami-html-deadline").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val accepting = thread(name = "lami-html-listener", isDaemon = true) {
        while (!closed.get()) {
            val client = try { socket.accept() } catch (_: Exception) { break }
            clients.add(client)
            if (closed.get()) {
                clients.remove(client)
                client.close()
                break
            }
            dispatch(client)
        }
    }

    private fun dispatch(client: Socket) {
        val headerDeadline = System.nanoTime() + HEADER_READ_TIMEOUT_NANOS
        var pendingTimeout: ScheduledFuture<*>? = null
        try {
            val timeout = scheduleSocketClose(client, headerDeadline)
            pendingTimeout = timeout
            workers.execute {
                try {
                    client.use { handle(it, headerDeadline, timeout) }
                } finally {
                    clients.remove(client)
                }
            }
        } catch (_: RejectedExecutionException) {
            pendingTimeout?.cancel(false)
            clients.remove(client)
            runCatching { client.close() }
        }
    }

    private fun scheduleSocketClose(client: Socket, deadline: Long): ScheduledFuture<*> =
        deadlines.schedule(
            // Closing the socket releases a worker blocked in either direction.
            Runnable { runCatching { client.close() } },
            deadline - System.nanoTime(),
            TimeUnit.NANOSECONDS,
        )

    private fun handle(client: Socket, headerDeadline: Long, headerTimeout: ScheduledFuture<*>) {
        try {
            val bytes = ByteArrayOutputStream()
            var end = 0L
            try {
                if (headerDeadline - System.nanoTime() <= 0) return
                val input = client.getInputStream()
                while (end != HEADER_END && bytes.size() < MAX_HEADER_BYTES) {
                    val next = input.read()
                    if (next < 0) return
                    bytes.write(next)
                    end = ((end shl 8) or next.toLong()) and 0xffffffffL
                }
            } finally {
                headerTimeout.cancel(false)
            }
            if (headerDeadline - System.nanoTime() <= 0) return
            if (end != HEADER_END) {
                reply(client, 431, "Request headers too large")
                return
            }
            val lines = bytes.toString("ISO-8859-1").split("\r\n")
            val request = lines.first().split(' ')
            if (request.size != 3 || request[2] !in listOf("HTTP/1.0", "HTTP/1.1")) { reply(client, 400, "Bad request"); return }
            val headers = lines.drop(1).filter { ':' in it }.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            if (headers["host"] != authority) { reply(client, 403, "Forbidden host"); return }
            val requestOrigin = headers["origin"]
            if (requestOrigin != null && requestOrigin != origin) { reply(client, 403, "Forbidden origin"); return }
            if (request[0] !in listOf("GET", "HEAD")) { reply(client, 405, "GET and HEAD only"); return }
            if (request[1].substringBefore('?') != path) {
                reply(client, 404, "この実行ページは終了しました。LAMIからもう一度開いてください。")
                return
            }
            reply(client, 200, content = page, head = request[0] == "HEAD")
        } catch (_: Exception) {
            // A closed tab or incomplete request must not stop other sessions.
        }
    }

    private fun reply(client: Socket, status: Int, message: String = "", content: ByteArray = message.toByteArray(Charsets.UTF_8), head: Boolean = false) {
        val reason = if (status == 200) "OK" else "Error"
        val headers = "HTTP/1.1 $status $reason\r\nContent-Type: ${if (status == 200) "text/html" else "text/plain"}; charset=utf-8\r\n" +
            "Content-Length: ${content.size}\r\nConnection: close\r\nCache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\n" +
            "Referrer-Policy: no-referrer\r\nX-DNS-Prefetch-Control: off\r\n" +
            "Cross-Origin-Opener-Policy: same-origin\r\n" +
            "Content-Security-Policy: $CONTENT_SECURITY_POLICY\r\n" +
            "Connection-Allowlist: (\"$url\")\r\n" +
            "Permissions-Policy: $permissionsPolicy\r\n\r\n"
        val responseTimeout = scheduleSocketClose(client, System.nanoTime() + RESPONSE_WRITE_TIMEOUT_NANOS)
        try {
            client.getOutputStream().apply {
                write(headers.toByteArray(Charsets.US_ASCII))
                if (!head) write(content)
                flush()
            }
        } finally {
            responseTimeout.cancel(false)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket.close() }
        workers.shutdownNow()
        deadlines.shutdownNow()
        clients.forEach { runCatching { it.close() } }
        clients.clear()
    }

    companion object {
        private const val HEADER_END = 0x0d0a0d0aL
        private const val MAX_HEADER_BYTES = 8_192
        private val HEADER_READ_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(3)
        private val RESPONSE_WRITE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(3)

        private fun openLoopbackListener() = ServerSocket().apply {
            reuseAddress = false
            try { bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8) }
            catch (error: Exception) {
                close()
                throw error
            }
        }

        private val random = SecureRandom()
        private fun randomToken(): String =
            ByteArray(24).also(random::nextBytes).joinToString("") { "%02x".format(it) }

        private const val CONTENT_SECURITY_POLICY =
            "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; " +
            "img-src data: blob:; media-src data: blob:; font-src data: blob:; " +
            "connect-src 'none'; object-src 'none'; worker-src 'none'; frame-src 'none'; " +
            "form-action 'none'; base-uri 'none'; frame-ancestors 'none'; sandbox allow-scripts"
    }
}
