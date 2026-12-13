package io.github.ninbyo02.remotest

import android.content.Context
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Production send diagnostics. Logging cannot prevent, repeat, or change an operation. */
class RemoTransmitter(context: Context) {
    private val diagnostics = RemoDiagnostics(context)

    internal fun prepareForSend(endpoint: String, checkActive: () -> Unit) {
        val client = RemoLocalClient(endpoint.removeSuffix("/messages"))
        val previous = lastAccepted
        if (previous?.endpoint == client.endpoint &&
            System.nanoTime() - previous.timeNs in 0 until RECENT_SEND_NS) return
        try {
            client.confirmSendConnection()
        } catch (error: RemoException) {
            // Only the read-only connection check may be repeated. The physical POST is one-shot.
            if (Thread.currentThread().isInterrupted ||
                (error.kind != RemoErrorKind.TIMEOUT && error.kind != RemoErrorKind.CONNECTION)) throw error
            checkActive()
            client.confirmSendConnection()
        }
    }

    fun send(endpoint: String, signal: RemoSignal, additionalQuietUs: Int = 0) {
        require(additionalQuietUs >= 0)
        val started = System.nanoTime()
        val trace = RemoTransportTrace(started)
        var response: RemoHttpResponse? = null
        var responseAt: Long? = null
        val client = RemoLocalClient(endpoint.removeSuffix("/messages")) {
            response = it
            responseAt = System.nanoTime()
        }
        val record = JSONObject().put("attempt_id", UUID.randomUUID().toString())
            .put("started_at_ms", System.currentTimeMillis()).put("endpoint", client.endpoint)
            .put("method", "POST").put("transport", "okhttp_complete_request_buffered_close")
            .put("outcome", "started").put("automatic_retry", false)
            .put("signal_frequency_khz", signal.freq).put("signal_pulse_count", signal.pulseCount)
            .put("signal_duration_us", signal.data.sumOf { it.toLong() })
            .put("payload_sha256", MessageDigest.getInstance("SHA-256")
                .digest(signal.toJson().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) })
            .put("ir_output_verified", false).put("appliance_receipt_verified", false)
        runCatching { diagnostics.recordSendAttempt(record) }
        try {
            client.send(signal, additionalQuietUs, trace)
            lastAccepted = AcceptedSend(client.endpoint, System.nanoTime())
            record.put("outcome", "http_accepted")
        } catch (error: Exception) {
            lastAccepted = null
            record.put("outcome", "failed_or_unconfirmed")
                .put("error_kind", (error as? RemoException)?.kind?.name ?: "UNEXPECTED")
                .put("error_class", error.javaClass.name)
                .put("error_message", error.message ?: JSONObject.NULL)
                .put("cause_class", error.cause?.javaClass?.name ?: JSONObject.NULL)
                .put("cause_message", error.cause?.message?.take(512) ?: JSONObject.NULL)
            throw error
        } finally {
            val observed = trace.snapshot()
            record.put("transport_trace", JSONObject().put("version", 1)
                .put("timings_ms", JSONObject(observed.timingsMs))
                .put("connection_attempts", observed.connectionAttempts)
                .put("socket_write_attempted", observed.writeAttempted)
                .put("socket_write_completed", observed.writeCompleted)
                .put("request_bytes", observed.requestBytes ?: JSONObject.NULL)
                .put("response_headers_http_status", observed.responseStatus ?: JSONObject.NULL)
                .put("failure_stage", observed.failureStage ?: if (record.optString("error_kind") == "HTTP") "http_status" else JSONObject.NULL)
                .put("error_class", observed.errorClass ?: JSONObject.NULL)
                .put("error_message", observed.errorMessage ?: JSONObject.NULL)
                .put("connect_timeout_ms", RemoLocalClient.TIMEOUT_MS)
                .put("read_timeout_ms", RemoLocalClient.TIMEOUT_MS)
                .put("write_timeout_ms", RemoLocalClient.TIMEOUT_MS))
            record.put("completed_at_ms", System.currentTimeMillis())
                .put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                .put("http_elapsed_ms", responseAt?.let { TimeUnit.NANOSECONDS.toMillis(it - started) } ?: JSONObject.NULL)
            response?.let {
                record.put("http_status", it.statusCode).put("server", it.server ?: JSONObject.NULL)
                    .put("content_type", it.contentType ?: JSONObject.NULL)
                    .put("response_bytes", it.receivedBytes).put("response_preview", it.body.take(1_024))
            }
            runCatching { diagnostics.recordSendAttempt(record, completed = true) }
        }
    }

    private data class AcceptedSend(val endpoint: String, val timeNs: Long)

    private companion object {
        val RECENT_SEND_NS = TimeUnit.SECONDS.toNanos(30)
        @Volatile var lastAccepted: AcceptedSend? = null
    }
}
