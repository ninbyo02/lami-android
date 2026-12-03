package io.github.ninbyo02.remotest

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Protocol
import okhttp3.Response

/** In-memory timings only. Observing a send must never perform IO or retry the command. */
internal class RemoTransportTrace(private val started: Long = System.nanoTime()) : EventListener() {
    private val times = linkedMapOf<String, Long>()
    private var attempts = 0
    private var bytes: Int? = null
    private var status: Int? = null
    private var failed: String? = null
    private var errorClass: String? = null
    private var errorMessage: String? = null

    @Synchronized private fun mark(name: String) {
        if (name !in times) times[name] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(0)
    }

    override fun callStart(call: Call) = mark("call_start")
    override fun dnsStart(call: Call, domainName: String) = mark("dns_start")
    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) = mark("dns_end")
    @Synchronized override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        attempts++; mark("connect_start")
    }
    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) = mark("connect_end")
    override fun requestHeadersStart(call: Call) = mark("request_headers_start")
    override fun requestBodyStart(call: Call) = mark("request_body_start")
    override fun requestBodyEnd(call: Call, byteCount: Long) = mark("request_body_buffered")
    // The pinned HTTP/1.1 implementation delivers HeadersStart after a blocking read.
    // Measure waiting from the actual socket write to HeadersEnd or callFailed instead.
    @Synchronized override fun responseHeadersEnd(call: Call, response: Response) {
        status = response.code; mark("response_headers_end")
    }
    override fun responseBodyEnd(call: Call, byteCount: Long) = mark("response_body_end")
    override fun callEnd(call: Call) = mark("call_end")

    /** Called at the actual coalesced socket write, after headers and body have been buffered. */
    @Synchronized fun writeStarted(size: Int) { bytes = size; mark("socket_write_start") }
    fun writeCompleted() = mark("socket_write_end")

    @Synchronized override fun callFailed(call: Call, ioe: IOException) {
        failed = when {
            "connect_end" !in times -> if ("connect_start" !in times && "dns_start" in times && "dns_end" !in times) "dns" else "connect"
            "socket_write_start" !in times -> "request_preparation"
            "socket_write_end" !in times -> "request_write"
            "response_headers_end" !in times -> "response_headers"
            else -> "response_body"
        }
        errorClass = ioe.javaClass.name; errorMessage = ioe.message?.take(512)
        mark("call_failed")
    }

    @Synchronized fun snapshot() = Snapshot(times.toMap(), attempts, bytes, status, failed, errorClass, errorMessage)

    data class Snapshot(val timingsMs: Map<String, Long>, val connectionAttempts: Int, val requestBytes: Int?,
        val responseStatus: Int?, val failureStage: String?, val errorClass: String?, val errorMessage: String?) {
        val writeAttempted get() = "socket_write_start" in timingsMs
        val writeCompleted get() = "socket_write_end" in timingsMs
    }
}
