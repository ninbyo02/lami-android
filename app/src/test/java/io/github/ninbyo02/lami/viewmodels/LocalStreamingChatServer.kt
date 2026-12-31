package io.github.ninbyo02.lami.viewmodels

import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.Executors
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import org.json.JSONObject

/** A loopback-only HTTP fixture using APIs also present on the Android test compile classpath. */
internal class LocalStreamingChatServer(
    private val nativeChat: ((JSONObject, BufferedWriter) -> Unit)? = null,
    private val management: ((String, String, String) -> Pair<Int, JSONObject>)? = null,
    private val chatStatus: Int = 200,
    private val listener: ServerSocket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")),
    private val responseHeaders: Map<String, String> = emptyMap(),
    private val responseContentType: String = "application/json",
    private val onChatClientDisconnected: (() -> Unit)? = null,
    private val chat: (JSONObject, BufferedWriter) -> Unit = { _, _ -> error("Unexpected chat request") },
) : Closeable {
    private val workers = Executors.newCachedThreadPool { task -> Thread(task, "shared-search-http").apply { isDaemon = true } }
    val url = "http://127.0.0.1:${listener.localPort}"
    private val accepting = thread(name = "shared-search-accept", isDaemon = true) {
        while (!listener.isClosed) {
            val socket = try { listener.accept() } catch (_: SocketException) { break }
            workers.execute {
                socket.use {
                    socket.soTimeout = 15_000
                    if (socket is SSLSocket) {
                        try {
                            socket.startHandshake()
                        } catch (_: SSLHandshakeException) {
                            return@use
                        }
                    }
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
                        if (headers.startsWith("POST /v1/chat/completions ") ||
                            headers.startsWith("POST /api/v1/chat/completions ")
                        ) {
                            out.write("HTTP/1.1 $chatStatus Fixture\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
                            chat(JSONObject(body.toString(Charsets.UTF_8)), out)
                            awaitChatClientDisconnect(input, out)
                        } else if (headers.startsWith("POST /api/chat ") && nativeChat != null) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nConnection: close\r\n\r\n")
                            nativeChat.invoke(JSONObject(body.toString(Charsets.UTF_8)), out)
                            awaitChatClientDisconnect(input, out)
                        } else if (management != null) {
                            val (status, json) = management(headers.substringBefore("\r\n"), headers, body.toString(Charsets.UTF_8))
                            val payload = json.toString()
                            val extraHeaders = responseHeaders.entries.joinToString("") { (name, value) -> "$name: $value\r\n" }
                            out.write("HTTP/1.1 $status Fixture\r\nContent-Type: $responseContentType\r\n" +
                                "Content-Length: ${payload.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n$extraHeaders\r\n")
                            out.write(payload)
                        } else out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}")
                    }
                }
            }
        }
    }

    private fun awaitChatClientDisconnect(input: InputStream, out: BufferedWriter) {
        val onDisconnected = onChatClientDisconnected ?: return
        try {
            out.flush()
            check(input.read() == -1) { "Unexpected data after the chat request" }
        } catch (_: SocketException) {
            // A client closing with unread response bytes can reset the connection.
        }
        onDisconnected()
    }

    override fun close() {
        listener.close()
        workers.shutdownNow()
        accepting.join(2_000)
    }
}
