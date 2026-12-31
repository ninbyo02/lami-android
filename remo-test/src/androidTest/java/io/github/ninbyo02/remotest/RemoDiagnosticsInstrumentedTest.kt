package io.github.ninbyo02.remotest

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises Android AtomicFile and JSON with isolated cache and files directories. */
@RunWith(AndroidJUnit4::class)
class RemoDiagnosticsInstrumentedTest {
    @Test
    fun sendHistoryRemainsBoundedAndSeparateFromReceiveDiagnostics() {
        withIsolatedDiagnostics { diagnostics, cache, files ->
            diagnostics.recordReceiveAttempt()
            val receiveFile = File(cache, RemoDiagnostics.RECEIVE_ATTEMPT_FILE)
            val original = receiveFile.readBytes()
            repeat(20) { index ->
                val value = JSONObject().put("attempt_id", index.toString()).put("outcome", "started")
                    .put("ir_output_verified", false).put("appliance_receipt_verified", false)
                diagnostics.recordSendAttempt(value)
                value.put("outcome", "http_accepted").put("http_status", 200)
                diagnostics.recordSendAttempt(value, completed = true)
            }
            val latest = JSONObject(File(files, RemoDiagnostics.SEND_ATTEMPT_FILE).readText())
            assertEquals("19", latest.getString("attempt_id"))
            val history = JSONObject(File(files, RemoDiagnostics.SEND_HISTORY_FILE).readText()).getJSONArray("attempts")
            assertEquals(16, history.length())
            assertEquals("4", history.getJSONObject(0).getString("attempt_id"))
            for (i in 0 until history.length()) {
                assertFalse(history.getJSONObject(i).getBoolean("ir_output_verified"))
                assertFalse(history.getJSONObject(i).getBoolean("appliance_receipt_verified"))
            }
            assertArrayEquals(original, receiveFile.readBytes())
        }
    }

    @Test
    fun parserSummarySurvivesALater404WithoutRawResponseOrExceptionText() {
        withIsolatedDiagnostics { diagnostics, cache, files ->
            val raw = "{\"format\":\"us\",\"data\":[532],\"extra\":\"test-private-response\"}"
            val error = assertThrows(RemoSignalParseException::class.java) { RemoSignal.parse(raw) }
            diagnostics.recordReceiveFailure(RemoException(
                "test-private-exception",
                error,
                RemoErrorKind.INVALID_RESPONSE,
                httpStatus = 200,
                response = response(raw),
            ))
            val parserFile = File(cache, RemoDiagnostics.READ_ERROR_FILE)
            val parserBytes = parserFile.readBytes()
            val summary = JSONObject(parserBytes.toString(Charsets.UTF_8))
            assertEquals(
                setOf("version", "recorded_at_ms", "outcome", "error_kind", "http_status", "received_bytes",
                    "http_response_is_from_failed_request", "parser_kind", "parser_field"),
                summary.keys().asSequence().toSet(),
            )
            assertEquals("INVALID_RESPONSE", summary.getString("error_kind"))
            assertEquals("MISSING_FIELD", summary.getString("parser_kind"))
            assertEquals("freq", summary.getString("parser_field"))
            assertEquals(200, summary.getInt("http_status"))
            assertEquals(raw.toByteArray().size, summary.getInt("received_bytes"))
            assertFalse(summary.toString().contains("test-private"))
            assertArrayEquals(parserBytes, File(cache, RemoDiagnostics.RECEIVE_ATTEMPT_FILE).readBytes())

            diagnostics.recordReceiveAttempt()
            diagnostics.recordReceiveResult(null, response("test-private-404-body", status = 404))
            val latest = requireNotNull(diagnostics.readLatestReceiveAttempt())
            assertEquals("no_signal", latest.getString("outcome"))
            assertEquals(404, latest.getInt("http_status"))
            assertFalse(latest.toString().contains("test-private"))
            assertArrayEquals(parserBytes, parserFile.readBytes())
            assertTrue(files.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun transportFailureDistinguishesAnEarlierResponseAndCancellationClearsIt() {
        withIsolatedDiagnostics { diagnostics, _, _ ->
            val earlier = response("test-private-prior-body", status = 404)
            diagnostics.recordReceiveAttempt()
            diagnostics.recordReceiveFailure(RemoException(
                "test-private-error", SocketTimeoutException("test-private-cause"), RemoErrorKind.TIMEOUT,
            ), earlier)
            val failed = requireNotNull(diagnostics.readLatestReceiveAttempt())
            assertEquals("failure", failed.getString("outcome"))
            assertEquals("TIMEOUT", failed.getString("error_kind"))
            assertFalse(failed.has("http_status"))
            val prior = failed.getJSONObject("last_http_response")
            assertEquals(setOf("http_status", "received_bytes"), prior.keys().asSequence().toSet())
            assertEquals(404, prior.getInt("http_status"))
            assertEquals(earlier.receivedBytes, prior.getInt("received_bytes"))
            assertFalse(failed.toString().contains("test-private"))

            diagnostics.recordReceiveFailure(InterruptedException("test-private-cancellation"))
            val cancelled = requireNotNull(diagnostics.readLatestReceiveAttempt())
            assertEquals("cancelled", cancelled.getString("outcome"))
            assertEquals("CANCELLED", cancelled.getString("error_kind"))
            assertFalse(cancelled.has("last_http_response"))
            assertFalse(cancelled.toString().contains("test-private"))
        }
    }

    @Test
    fun successAndOutOfRangeSignalKeepNumericDiagnosticsWithoutWaveforms() {
        withIsolatedDiagnostics { diagnostics, cache, _ ->
            val signal = RemoSignal("us", 31, listOf(65_535, 500, 65_535))
            diagnostics.recordReceiveResult(signal, response(signal.toJson()))
            val received = requireNotNull(diagnostics.readLatestReceiveAttempt())
            assertEquals("success", received.getString("outcome"))
            assertEquals(31, received.getInt("signal_frequency_khz"))
            assertEquals(3, received.getInt("signal_pulse_count"))
            assertFalse(received.getBoolean("new_button_press_verified"))
            assertEquals(
                setOf("version", "recorded_at_ms", "outcome", "http_status", "received_bytes",
                    "signal_frequency_khz", "signal_pulse_count", "new_button_press_verified"),
                received.keys().asSequence().toSet(),
            )

            val raw = "{\"format\":\"us\",\"freq\":91,\"data\":[500]}"
            val error = assertThrows(RemoSignalParseException::class.java) { RemoSignal.parse(raw) }
            diagnostics.recordReceiveFailure(RemoException(
                error.message.orEmpty(), error, RemoErrorKind.INVALID_RESPONSE, response = response(raw),
            ))
            val rejected = requireNotNull(diagnostics.readLatestReceiveAttempt())
            assertEquals("INVALID_FIELD", rejected.getString("parser_kind"))
            assertEquals("freq", rejected.getString("parser_field"))
            assertEquals(91, rejected.getInt("signal_frequency_khz"))
            assertFalse(rejected.has("signal_pulse_count"))
            assertTrue(File(cache, RemoDiagnostics.READ_ERROR_FILE).isFile)
        }
    }

    @Test
    fun unknownParserFieldsAndLargeMalformedBodiesStayOutOfTheCache() {
        withIsolatedDiagnostics { diagnostics, cache, _ ->
            val raw = "test-private-payload".repeat(32_768)
            val parser = RemoSignalParseException(
                "test-private-parser-message", RemoSignalParseError.MALFORMED_JSON,
                field = "test-private-field", cause = IllegalArgumentException("test-private-cause"),
            )
            diagnostics.recordReceiveFailure(RemoException(
                "test-private-error", parser, RemoErrorKind.INVALID_RESPONSE, response = response(raw),
            ))
            for (name in listOf(RemoDiagnostics.RECEIVE_ATTEMPT_FILE, RemoDiagnostics.READ_ERROR_FILE)) {
                val file = File(cache, name)
                val summary = JSONObject(file.readText())
                assertTrue(file.length() < 1024)
                assertFalse(summary.toString().contains("test-private"))
                assertFalse(summary.has("parser_field"))
                assertEquals("MALFORMED_JSON", summary.getString("parser_kind"))
                assertEquals(raw.toByteArray().size, summary.getInt("received_bytes"))
            }
        }
    }

    @Test
    fun readDiscardsExpiredFutureDatedAndCorruptSummaries() {
        withIsolatedDiagnostics { diagnostics, cache, _ ->
            assertNull(diagnostics.readLatestReceiveAttempt())
            val file = File(cache, RemoDiagnostics.RECEIVE_ATTEMPT_FILE)
            diagnostics.recordReceiveAttempt()
            val fresh = requireNotNull(diagnostics.readLatestReceiveAttempt())
            assertEquals("started", fresh.getString("outcome"))
            val now = System.currentTimeMillis()
            listOf(
                JSONObject(fresh.toString()).put("recorded_at_ms", now - TimeUnit.HOURS.toMillis(24)).toString(),
                JSONObject(fresh.toString()).put("recorded_at_ms", now + TimeUnit.HOURS.toMillis(1)).toString(),
                "not-json",
                "{} trailing",
            ).forEach { staleOrCorrupt ->
                file.writeText(staleOrCorrupt)
                assertNull(diagnostics.readLatestReceiveAttempt())
                assertFalse(file.exists())
            }
        }
    }

    @Test
    fun cleanupDeletesLegacyFilesAndExpiredParserSummaries() {
        withIsolatedDiagnostics { diagnostics, cache, files ->
            val names = listOf("remo-last-http-response.json", RemoDiagnostics.RECEIVE_ATTEMPT_FILE, RemoDiagnostics.READ_ERROR_FILE)
            for (name in names) {
                for (suffix in listOf("", ".bak", ".new")) {
                    File(files, name + suffix).writeText("test-private-legacy")
                }
            }
            val sendFile = File(files, RemoDiagnostics.SEND_ATTEMPT_FILE).apply { writeText("test-send") }
            val registeredData = File(files, "test-registered-signal").apply { writeText("test-signal") }
            val parserFile = File(cache, RemoDiagnostics.READ_ERROR_FILE).apply {
                val expired = JSONObject().put("version", 1)
                    .put("recorded_at_ms", System.currentTimeMillis() - TimeUnit.HOURS.toMillis(24))
                writeText(expired.toString())
            }

            diagnostics.cleanupReceiveDiagnostics()

            assertEquals(setOf(sendFile.name, registeredData.name), files.list().orEmpty().toSet())
            assertEquals("test-send", sendFile.readText())
            assertEquals("test-signal", registeredData.readText())
            assertFalse(parserFile.exists())
        }
    }

    private fun response(body: String, status: Int = 200) = RemoHttpResponse(
        "GET", status, "test-private-content-type", "test-private-server", body,
    )

    private fun withIsolatedDiagnostics(action: (RemoDiagnostics, File, File) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(target.cacheDir, "remo-diagnostics-test-${UUID.randomUUID()}")
        val cache = File(root, "cache").apply { check(mkdirs()) }
        val files = File(root, "files").apply { check(mkdirs()) }
        val isolatedContext = object : ContextWrapper(target) {
            override fun getCacheDir(): File = cache
            override fun getFilesDir(): File = files
        }
        try {
            action(RemoDiagnostics(isolatedContext), cache, files)
        } finally {
            root.deleteRecursively()
        }
    }
}
