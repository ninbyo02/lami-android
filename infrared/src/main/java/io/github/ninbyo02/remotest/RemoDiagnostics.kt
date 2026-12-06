package io.github.ninbyo02.remotest

import android.content.Context
import android.util.AtomicFile
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Keep the received bytes and parser cause privately, so a later 404 cannot erase the failure. */
class RemoDiagnostics(private val context: Context) {
    /** Separate from receive diagnostics and registrations; no signal payload is stored here. */
    fun recordSendAttempt(value: JSONObject, completed: Boolean = false) = synchronized(SEND_LOCK) {
        val record = baseJson()
        value.keys().forEach { key -> record.put(key, value.get(key)) }
        write(SEND_ATTEMPT_FILE, record)
        if (completed) {
            val old = runCatching {
                JSONObject(AtomicFile(File(context.filesDir, SEND_HISTORY_FILE)).readFully().toString(Charsets.UTF_8))
                    .getJSONArray("attempts")
            }.getOrNull() ?: JSONArray()
            val kept = JSONArray()
            for (i in (old.length() - 15).coerceAtLeast(0) until old.length()) kept.put(old.getJSONObject(i))
            kept.put(record)
            write(SEND_HISTORY_FILE, JSONObject().put("version", 1).put("attempts", kept))
        }
    }

    /** A fresh record clears the previous attempt's result without erasing parser/HTTP history. */
    fun recordReceiveAttempt(endpoint: String) {
        write(RECEIVE_ATTEMPT_FILE, receiveJson(endpoint, "started"))
    }

    /** A buffered signal is not evidence that the user pressed a new physical button. */
    fun recordReceiveResult(endpoint: String, signal: RemoSignal?, response: RemoHttpResponse?) {
        val json = receiveJson(endpoint, if (signal == null) "no_signal" else "success")
        response?.let { addHttpFields(json, it, boundedBody = true) }
        signal?.let {
            json.put("signal_frequency_khz", it.frequencyKhz)
                .put("signal_pulse_count", it.pulseCount)
                .put("new_button_press_verified", false)
        }
        write(RECEIVE_ATTEMPT_FILE, json)
    }

    /** Transport failures have no invented HTTP status; a preceding response is labelled separately. */
    fun recordReceiveFailure(endpoint: String, error: Throwable, response: RemoHttpResponse? = null) {
        val json = receiveJson(endpoint, if (error is InterruptedException) "cancelled" else "failure")
            .put("error_kind", (error as? RemoException)?.kind?.name
                ?: if (error is InterruptedException) "CANCELLED" else "UNEXPECTED")
            .put("error_class", error.javaClass.name)
            .put("error_message", error.message ?: JSONObject.NULL)
            .put("cause_class", error.cause?.javaClass?.name ?: JSONObject.NULL)
            .put("cause_message", error.cause?.message ?: JSONObject.NULL)
        val currentResponse = (error as? RemoException)?.response
        if (currentResponse != null) {
            addHttpFields(json, currentResponse, boundedBody = true)
                .put("http_response_is_from_failed_request", true)
        } else if (response != null) {
            json.put("last_http_response", addHttpFields(JSONObject(), response, boundedBody = true))
        }
        (error.cause as? RemoSignalParseException)?.let {
            json.put("parser_kind", it.kind.name)
                .put("parser_field", it.field ?: JSONObject.NULL)
                .put("parser_detail", it.cause?.message ?: JSONObject.NULL)
        }
        write(RECEIVE_ATTEMPT_FILE, json)
    }

    /** Passive recovery for the details UI; it never connects to Remo or changes old history. */
    fun readLatestReceiveAttempt(): JSONObject? = runCatching {
        val raw = AtomicFile(File(context.filesDir, RECEIVE_ATTEMPT_FILE)).readFully().toString(Charsets.UTF_8)
        val tokenizer = JSONTokener(raw)
        val value = tokenizer.nextValue()
        require(value is JSONObject && tokenizer.nextClean() == '\u0000')
        value
    }.getOrNull()

    fun recordResponse(response: RemoHttpResponse) {
        write("remo-last-http-response.json", responseJson(response))
    }

    fun recordFailure(error: RemoException) {
        val response = error.response ?: return
        val parser = error.cause as? RemoSignalParseException
        val json = responseJson(response)
            .put("error_kind", error.kind.name)
            .put("error_message", error.message)
            .put("parser_kind", parser?.kind?.name ?: JSONObject.NULL)
            .put("parser_field", parser?.field ?: JSONObject.NULL)
            .put("parser_detail", parser?.cause?.message ?: JSONObject.NULL)
        write("remo-last-read-error.json", json)
    }

    private fun receiveJson(endpoint: String, outcome: String): JSONObject = baseJson()
        .put("endpoint", endpoint)
        .put("outcome", outcome)

    @Suppress("DEPRECATION")
    private fun baseJson(): JSONObject = JSONObject()
        .put("recorded_at_ms", System.currentTimeMillis())
        .put("app_version", context.packageManager.getPackageInfo(context.packageName, 0).versionName)

    private fun responseJson(response: RemoHttpResponse): JSONObject = addHttpFields(baseJson(), response)

    private fun addHttpFields(json: JSONObject, response: RemoHttpResponse, boundedBody: Boolean = false): JSONObject = json
        .put("method", response.method)
        .put("http_status", response.statusCode)
        .put("content_type", response.contentType ?: JSONObject.NULL)
        .put("server", response.server ?: JSONObject.NULL)
        .put("content_length", response.contentLength ?: JSONObject.NULL)
        .put("received_bytes", response.receivedBytes)
        .put("body", if (boundedBody) boundedHttpBody(response.body) else response.body)
        .apply {
            if (boundedBody) put("body_truncated", response.body.toByteArray(Charsets.UTF_8).size > RemoLocalClient.MAX_RESPONSE_BYTES)
        }

    private fun boundedHttpBody(body: String): String {
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (bytes.size <= RemoLocalClient.MAX_RESPONSE_BYTES) return body
        var end = RemoLocalClient.MAX_RESPONSE_BYTES
        // Do not create a replacement character from a cut UTF-8 sequence at the byte boundary.
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return bytes.copyOfRange(0, end).toString(Charsets.UTF_8)
    }

    private fun write(name: String, json: JSONObject) {
        val file = AtomicFile(File(context.filesDir, name))
        val stream = file.startWrite()
        try {
            stream.write(json.toString(2).toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    companion object {
        const val RECEIVE_ATTEMPT_FILE = "remo-last-receive-attempt.json"
        const val SEND_ATTEMPT_FILE = "remo-last-send-attempt.json"
        const val SEND_HISTORY_FILE = "remo-send-history.json"
        private val SEND_LOCK = Any()
    }
}
