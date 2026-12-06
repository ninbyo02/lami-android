package io.github.ninbyo02.remotest

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore

/**
 * An explicitly invoked, read-only check from LAMI's own network context. Instrumentation.start()
 * runs onStart on its worker thread. This performs exactly one GET; it never polls, sends infrared,
 * opens a screen, changes preferences, or overwrites the user's existing diagnostic files.
 */
class RemoConnectionDiagnostic : Instrumentation() {
    private var request = Bundle()

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        request = arguments?.let(::Bundle) ?: Bundle()
        start()
    }

    override fun onStart() {
        val result = Bundle().apply {
            putString("method", "GET")
            putInt("get_attempts", 0)
            putBoolean("post_sent", false)
            putBoolean("infrared_emitted", false)
            putBoolean("preferences_written", false)
            putBoolean("diagnostic_files_written", false)
            putBoolean("signal_available", false)
            putLong("started_at_ms", System.currentTimeMillis())
        }
        val started = SystemClock.elapsedRealtime()
        var response: RemoHttpResponse? = null
        var failure: Exception? = null
        try {
            val target = targetContext.applicationContext ?: targetContext
            require(target.packageName == TARGET_PACKAGE) { "This diagnostic may target only LAMI." }
            check(Looper.myLooper() != Looper.getMainLooper()) { "The GET must run off the main thread." }
            result.putString("target_package", target.packageName)
            val host = if (request.containsKey("host")) request.getString("host") else
                target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
                    .getString("host", null)
            require(!host.isNullOrBlank()) { "Specify host or save the learning Remo address in LAMI first." }
            val client = RemoLocalClient(host) { response = it }
            result.putString("endpoint", client.endpoint)
            result.putInt("get_attempts", 1)
            val signal = client.receive()
            result.putBoolean("signal_available", signal != null)
            signal?.let {
                result.putInt("signal_freq", it.frequencyKhz)
                result.putInt("signal_interval_count", it.pulseCount)
                result.putLong("signal_duration_us", it.data.sumOf(Int::toLong))
            }
            result.putBoolean("diagnostic_succeeded", true)
        } catch (error: Exception) {
            failure = error
            if (error is RemoException) response = error.response ?: response
            result.putBoolean("diagnostic_succeeded", false)
            result.putString("error_kind", (error as? RemoException)?.kind?.name
                ?: if (error is IllegalArgumentException) "INPUT" else "UNEXPECTED")
            result.putString("error_message", error.message.orEmpty().take(1_024))
            result.putString("cause", generateSequence<Throwable>(error) { it.cause }.take(6)
                .joinToString("\n") { "${it.javaClass.name}: ${it.message.orEmpty().take(512)}" })
        }
        result.putLong("elapsed_ms", SystemClock.elapsedRealtime() - started)
        result.putBoolean("http_response_received", response != null)
        response?.let {
            result.putInt("http_status", it.statusCode)
            result.putString("server", it.server)
            result.putString("content_type", it.contentType)
            it.contentLength?.let { length -> result.putLong("content_length", length) }
            result.putInt("received_bytes", it.receivedBytes)
            if (failure != null) {
                result.putString("body_preview", it.body.take(BODY_PREVIEW_CHARACTERS))
                result.putBoolean("body_preview_truncated", it.body.length > BODY_PREVIEW_CHARACTERS)
            }
        }
        result.putString("stream", when {
            failure != null -> "\nOne read-only GET failed; see error_kind and response metadata. No retry or write was performed.\n"
            result.getBoolean("signal_available") -> "\nOne read-only GET returned the latest buffered signal. This does not prove a new remote press.\n"
            else -> "\nOne read-only GET completed without a buffered signal. No retry or write was performed.\n"
        })
        finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }

    private companion object {
        const val TARGET_PACKAGE = "io.github.ninbyo02.lami"
        const val BODY_PREVIEW_CHARACTERS = 1_024
    }
}
