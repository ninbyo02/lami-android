package io.github.ninbyo02.remotest

import android.content.Context
import android.util.AtomicFile
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Stores short-lived receive summaries and a separate send history. */
class RemoDiagnostics(private val context: Context) {
    /** Separate from receive diagnostics and registrations; no signal payload is stored here. */
    fun recordSendAttempt(value: JSONObject, completed: Boolean = false) = synchronized(SEND_LOCK) {
        val record = baseJson()
        value.keys().forEach { key -> record.put(key, value.get(key)) }
        write(context.filesDir, SEND_ATTEMPT_FILE, record)
        if (completed) {
            val old = runCatching {
                JSONObject(AtomicFile(File(context.filesDir, SEND_HISTORY_FILE)).readFully().toString(Charsets.UTF_8))
                    .getJSONArray("attempts")
            }.getOrNull() ?: JSONArray()
            val kept = JSONArray()
            for (i in (old.length() - 15).coerceAtLeast(0) until old.length()) kept.put(old.getJSONObject(i))
            kept.put(record)
            write(context.filesDir, SEND_HISTORY_FILE, JSONObject().put("version", 1).put("attempts", kept))
        }
    }

    fun recordReceiveAttempt() = synchronized(RECEIVE_LOCK) {
        val now = System.currentTimeMillis()
        pruneReceiveDiagnostics(now)
        write(context.cacheDir, RECEIVE_ATTEMPT_FILE, receiveJson("started", now))
    }

    /** A buffered signal is not evidence that the user pressed a new physical button. */
    fun recordReceiveResult(signal: RemoSignal?, response: RemoHttpResponse?) = synchronized(RECEIVE_LOCK) {
        val json = receiveJson(if (signal == null) "no_signal" else "success")
        response?.let { addHttpSummary(json, it) }
        signal?.let {
            json.put("signal_frequency_khz", it.frequencyKhz)
                .put("signal_pulse_count", it.pulseCount)
                .put("new_button_press_verified", false)
        }
        write(context.cacheDir, RECEIVE_ATTEMPT_FILE, json)
    }

    /** Transport failures have no invented HTTP status; a preceding response is labelled separately. */
    fun recordReceiveFailure(error: Throwable, response: RemoHttpResponse? = null) = synchronized(RECEIVE_LOCK) {
        val remoError = error as? RemoException
        val json = receiveJson(if (error is InterruptedException) "cancelled" else "failure")
            .put("error_kind", remoError?.kind?.name
                ?: if (error is InterruptedException) "CANCELLED" else "UNEXPECTED")
        val currentResponse = remoError?.response
        if (currentResponse != null) {
            addHttpSummary(json, currentResponse)
                .put("http_response_is_from_failed_request", true)
        } else {
            remoError?.httpStatus?.let { json.put("http_status", it) }
            response?.let { json.put("last_http_response", addHttpSummary(JSONObject(), it)) }
        }
        val parser = remoError?.cause as? RemoSignalParseException
        if (parser != null) {
            json.put("parser_kind", parser.kind.name)
            val field = parser.field
            when {
                field == "format" || field == "freq" || field == "data" -> json.put("parser_field", field)
                field?.startsWith("data[") == true -> json.put("parser_field", "data")
            }
            parser.observedFrequencyKhz?.let { json.put("signal_frequency_khz", it) }
        }
        write(context.cacheDir, RECEIVE_ATTEMPT_FILE, json)
        // A later empty response or transport failure still leaves the most recent parse summary.
        if (parser != null) write(context.cacheDir, READ_ERROR_FILE, json)
    }

    fun cleanupReceiveDiagnostics() {
        synchronized(RECEIVE_LOCK) {
            pruneReceiveDiagnostics(System.currentTimeMillis())
        }
    }

    /** Recheck expiry whenever the learning screen opens the details. */
    fun readLatestReceiveAttempt(): JSONObject? = synchronized(RECEIVE_LOCK) {
        pruneReceiveDiagnostics(System.currentTimeMillis())
    }

    private fun receiveJson(outcome: String, now: Long = System.currentTimeMillis()): JSONObject = JSONObject()
        .put("version", RECEIVE_VERSION)
        .put("recorded_at_ms", now)
        .put("outcome", outcome)

    @Suppress("DEPRECATION")
    private fun baseJson(): JSONObject = JSONObject()
        .put("recorded_at_ms", System.currentTimeMillis())
        .put("app_version", context.packageManager.getPackageInfo(context.packageName, 0).versionName)

    private fun addHttpSummary(json: JSONObject, response: RemoHttpResponse): JSONObject = json
        .put("http_status", response.statusCode)
        .put("received_bytes", response.receivedBytes)

    private fun pruneReceiveDiagnostics(now: Long): JSONObject? {
        for (name in LEGACY_RECEIVE_FILES) {
            AtomicFile(File(context.filesDir, name)).delete()
            // Older framework versions use .bak only and may leave a .new from an interrupted write.
            File(context.filesDir, "$name.new").delete()
        }
        readFreshSummary(READ_ERROR_FILE, now)
        return readFreshSummary(RECEIVE_ATTEMPT_FILE, now)
    }

    private fun readFreshSummary(name: String, now: Long): JSONObject? {
        val file = AtomicFile(File(context.cacheDir, name))
        val json = runCatching {
            val raw = file.readFully().toString(Charsets.UTF_8)
            val tokenizer = JSONTokener(raw)
            val value = tokenizer.nextValue()
            require(value is JSONObject && tokenizer.nextClean() == '\u0000')
            value
        }.getOrNull()
        val recordedAt = json?.optLong("recorded_at_ms", 0) ?: 0
        if (json?.optInt("version") == RECEIVE_VERSION && recordedAt > 0 &&
            recordedAt <= now && now - recordedAt < RETENTION_MILLIS) return json
        file.delete()
        return null
    }

    private fun write(directory: File, name: String, json: JSONObject) {
        val file = AtomicFile(File(directory, name))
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
        const val READ_ERROR_FILE = "remo-last-read-error.json"
        const val SEND_ATTEMPT_FILE = "remo-last-send-attempt.json"
        const val SEND_HISTORY_FILE = "remo-send-history.json"
        private const val RECEIVE_VERSION = 1
        private const val RETENTION_MILLIS = 24 * 60 * 60 * 1000L
        private val LEGACY_RECEIVE_FILES = listOf("remo-last-http-response.json", RECEIVE_ATTEMPT_FILE, READ_ERROR_FILE)
        private val RECEIVE_LOCK = Any()
        private val SEND_LOCK = Any()
    }
}
