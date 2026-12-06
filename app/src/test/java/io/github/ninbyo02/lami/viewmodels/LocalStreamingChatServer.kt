package io.github.ninbyo02.lami.viewmodels

import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import org.json.JSONObject

/** A loopback-only HTTP fixture using APIs also present on the Android test compile classpath. */
internal class LocalStreamingChatServer(
    private val nativeGenerate: ((JSONObject, BufferedWriter) -> Unit)? = null,
    private val chat: (JSONObject, BufferedWriter) -> Unit,
) : Closeable {
    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val workers = Executors.newCachedThreadPool { task -> Thread(task, "shared-search-http").apply { isDaemon = true } }
    val url = "http://127.0.0.1:${listener.localPort}"
    private val accepting = thread(name = "shared-search-accept", isDaemon = true) {
        while (!listener.isClosed) {
            val socket = try { listener.accept() } catch (_: java.net.SocketException) { break }
            workers.execute {
                socket.use {
                    socket.soTimeout = 15_000
                    val input = socket.getInputStream().buffered()
                    val bytes = ByteArrayOutputStream()
                    var end = 0L
                    while (end != 0x0d0a0d0aL) {
                        check(bytes.size() < 16_384)
                        val next = input.read()
                        check(next >= 0)
                        bytes.write(next)
                        end = ((end shl 8) or next.toLong()) and 0xffffffffL
                    }
                    val headers = bytes.toString("ISO-8859-1")
                    val length = Regex("(?im)^Content-Length: *([0-9]+)").find(headers)?.groupValues?.get(1)?.toInt() ?: 0
                    check(length in 0..65_536)
                    val body = ByteArray(length)
                    DataInputStream(input).readFully(body)
                    socket.getOutputStream().bufferedWriter(Charsets.UTF_8).use { out ->
                        if (headers.startsWith("POST /v1/chat/completions ")) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
                            chat(JSONObject(body.toString(Charsets.UTF_8)), out)
                        } else if (headers.startsWith("POST /api/generate ") && nativeGenerate != null) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nConnection: close\r\n\r\n")
                            nativeGenerate.invoke(JSONObject(body.toString(Charsets.UTF_8)), out)
                        } else out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}")
                    }
                }
            }
        }
    }

    override fun close() {
        listener.close()
        workers.shutdownNow()
        accepting.join(2_000)
    }
}
