package io.github.ninbyo02.remotest

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.SocketTimeoutException
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises Android AtomicFile/JSON against a unique temporary directory, without user data. */
@RunWith(AndroidJUnit4::class)
class RemoDiagnosticsInstrumentedTest {
    @Test fun sendHistoryIsBoundedAndCannotEraseReceiveDiagnosticsOrClaimApplianceReceipt() {
        withIsolatedDiagnostics { diagnostics, directory ->
            diagnostics.recordReceiveAttempt("http://192.0.2.15/messages")
            val receiveFile = File(directory, RemoDiagnostics.RECEIVE_ATTEMPT_FILE)
            val original = receiveFile.readBytes()
            repeat(20) { index ->
                val value = JSONObject().put("attempt_id", index.toString()).put("outcome", "started")
                    .put("ir_output_verified", false).put("appliance_receipt_verified", false)
                diagnostics.recordSendAttempt(value)
                value.put("outcome", "http_accepted").put("http_status", 200)
                diagnostics.recordSendAttempt(value, completed = true)
            }
            val latest = JSONObject(File(directory, RemoDiagnostics.SEND_ATTEMPT_FILE).readText())
            assertEquals("19", latest.getString("attempt_id"))
            val history = JSONObject(File(directory, RemoDiagnostics.SEND_HISTORY_FILE).readText()).getJSONArray("attempts")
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
    fun later404RetainsOriginalMissingFieldResponseAndUpdatesLatestHttpResponse() {
        withIsolatedDiagnostics { diagnostics, directory ->
            val rawBody = " \n{\"format\":\"us\",\"data\":[100,0,200],\"note\":\"診断用の応答\"}\t "
            val byteCount = rawBody.toByteArray(Charsets.UTF_8).size
            assertTrue("Fixture must distinguish UTF-8 bytes from character count", byteCount > rawBody.length)
            val parserError = assertThrows(RemoSignalParseException::class.java) { RemoSignal.parse(rawBody) }
            assertEquals(RemoSignalParseError.MISSING_FIELD, parserError.kind)
            assertEquals("freq", parserError.field)
            val originalResponse = RemoHttpResponse(
                method = "GET",
                statusCode = 200,
                contentType = "application/json",
                server = "Remo/1.0.79-gbbcb0e8",
                body = rawBody,
                contentLength = byteCount.toLong(),
                receivedBytes = byteCount,
            )
            diagnostics.recordResponse(originalResponse)
            diagnostics.recordFailure(RemoException(
                message = "受信データに freq がありません。",
                cause = parserError,
                kind = RemoErrorKind.INVALID_RESPONSE,
                httpStatus = 200,
                response = originalResponse,
            ))
            val failureFile = File(directory, "remo-last-read-error.json")
            val originalFailureBytes = failureFile.readBytes()

            diagnostics.recordResponse(RemoHttpResponse(
                method = "GET",
                statusCode = 404,
                contentType = "text/plain",
                server = "Remo/1.0.79-gbbcb0e8",
                body = "",
                contentLength = 0,
            ))

            assertArrayEquals("A later HTTP response must not replace the parser failure", originalFailureBytes, failureFile.readBytes())
            val failure = JSONObject(failureFile.readText(Charsets.UTF_8))
            assertEquals(rawBody, failure.getString("body"))
            assertEquals(200, failure.getInt("http_status"))
            assertEquals("MISSING_FIELD", failure.getString("parser_kind"))
            assertEquals("freq", failure.getString("parser_field"))
            assertEquals("INVALID_RESPONSE", failure.getString("error_kind"))
            assertEquals(byteCount, failure.getInt("received_bytes"))
            assertEquals(byteCount.toLong(), failure.getLong("content_length"))
            assertEquals(originalResponse.server, failure.getString("server"))
            assertTrue(failure.getLong("recorded_at_ms") > 0)

            val latestHttp = JSONObject(File(directory, "remo-last-http-response.json").readText(Charsets.UTF_8))
            assertEquals(404, latestHttp.getInt("http_status"))
            assertEquals("", latestHttp.getString("body"))
            assertEquals(0, latestHttp.getInt("received_bytes"))
            assertEquals(0L, latestHttp.getLong("content_length"))
            assertEquals("text/plain", latestHttp.getString("content_type"))
        }
    }

    @Test
    fun malformedJsonDiagnosticPreservesParserCauseAndUntrimmedBody() {
        withIsolatedDiagnostics { diagnostics, directory ->
            val rawBody = " \n{\"format\":\"us\",\"freq\":38,\"data\":[100,"
            val parserError = assertThrows(RemoSignalParseException::class.java) { RemoSignal.parse(rawBody) }
            assertEquals(RemoSignalParseError.MALFORMED_JSON, parserError.kind)
            diagnostics.recordFailure(RemoException(
                message = "応答を読み取れませんでした。",
                cause = parserError,
                kind = RemoErrorKind.INVALID_RESPONSE,
                httpStatus = 200,
                response = RemoHttpResponse("GET", 200, "application/json", "Remo/test", rawBody),
            ))

            val failure = JSONObject(File(directory, "remo-last-read-error.json").readText(Charsets.UTF_8))
            assertEquals(rawBody, failure.getString("body"))
            assertEquals("MALFORMED_JSON", failure.getString("parser_kind"))
            assertTrue(failure.isNull("parser_field"))
            assertEquals(parserError.cause!!.message, failure.getString("parser_detail"))
            assertEquals(rawBody.toByteArray(Charsets.UTF_8).size, failure.getInt("received_bytes"))
            assertTrue(failure.isNull("content_length"))
        }
    }

    @Test
    fun transportFailureRecordsTheCurrentAttemptWithoutPretendingAnOldResponseIsCurrent() {
        withIsolatedDiagnostics { diagnostics, directory ->
            val oldResponse = RemoHttpResponse("GET", 200, "application/json", "Remo/test", "{\"old\":true}")
            diagnostics.recordResponse(oldResponse)
            diagnostics.recordFailure(RemoException("以前のパース失敗", kind = RemoErrorKind.INVALID_RESPONSE, response = oldResponse))
            val oldHttp = File(directory, "remo-last-http-response.json").readBytes()
            val oldParser = File(directory, "remo-last-read-error.json").readBytes()
            val endpoint = "http://192.0.2.15/messages"
            val before = System.currentTimeMillis()
            diagnostics.recordReceiveAttempt(endpoint)
            var latest = latestAttempt(directory)
            assertEquals("started", latest.getString("outcome"))
            assertEquals(endpoint, latest.getString("endpoint"))
            assertFalse(latest.has("http_status"))

            val cause = SocketTimeoutException("read timed out")
            diagnostics.recordReceiveFailure(endpoint, RemoException("Remoとの通信がタイムアウトしました。",
                cause, RemoErrorKind.TIMEOUT), oldResponse)
            latest = latestAttempt(directory)
            assertEquals("failure", latest.getString("outcome"))
            assertEquals("TIMEOUT", latest.getString("error_kind"))
            assertEquals(endpoint, latest.getString("endpoint"))
            assertEquals(SocketTimeoutException::class.java.name, latest.getString("cause_class"))
            assertEquals("read timed out", latest.getString("cause_message"))
            assertTrue(latest.getLong("recorded_at_ms") >= before)
            assertFalse("A transport error cannot invent an HTTP status.", latest.has("http_status"))
            assertEquals(200, latest.getJSONObject("last_http_response").getInt("http_status"))
            assertArrayEquals(oldHttp, File(directory, "remo-last-http-response.json").readBytes())
            assertArrayEquals(oldParser, File(directory, "remo-last-read-error.json").readBytes())

            diagnostics.recordReceiveFailure(endpoint, RemoException("接続できません。", kind = RemoErrorKind.CONNECTION))
            latest = latestAttempt(directory)
            assertEquals("CONNECTION", latest.getString("error_kind"))
            assertFalse(latest.has("http_status"))
            assertFalse(latest.has("last_http_response"))
            assertTrue(latest.isNull("cause_class"))
            diagnostics.recordReceiveFailure(endpoint, InterruptedException("受信待ちを中止しました。"))
            latest = latestAttempt(directory)
            assertEquals("cancelled", latest.getString("outcome"))
            assertEquals("CANCELLED", latest.getString("error_kind"))
            assertFalse(latest.has("http_status"))
            diagnostics.recordReceiveAttempt(endpoint)
            latest = latestAttempt(directory)
            assertEquals("started", latest.getString("outcome"))
            assertFalse(latest.has("error_kind"))
            assertFalse(latest.has("last_http_response"))
        }
    }

    @Test
    fun receiveResultsSummarizeTheBufferedSignalAndNoSignalClearsThePreviousSummary() {
        withIsolatedDiagnostics { diagnostics, directory ->
            val endpoint = "http://192.0.2.15/messages"
            val signal = RemoSignal("us", 31, listOf(65_535, 500, 65_535))
            diagnostics.recordReceiveResult(endpoint, signal,
                RemoHttpResponse("GET", 200, "application/json", "Remo/test", signal.toJson()))
            var latest = latestAttempt(directory)
            assertEquals("success", latest.getString("outcome"))
            assertEquals(31, latest.getInt("signal_frequency_khz"))
            assertEquals(3, latest.getInt("signal_pulse_count"))
            assertFalse(latest.getBoolean("new_button_press_verified"))
            assertEquals(signal.toJson(), latest.getString("body"))
            assertEquals(listOf(65_535, 500, 65_535), signal.data)

            diagnostics.recordReceiveResult(endpoint, null, null)
            latest = latestAttempt(directory)
            assertEquals("no_signal", latest.getString("outcome"))
            assertFalse(latest.has("signal_frequency_khz"))
            assertFalse(latest.has("signal_pulse_count"))
            assertFalse(latest.has("http_status"))
            assertFalse(latest.has("body"))
        }
    }

    @Test
    fun currentParserFailureKeepsItsHttpPayloadAndParserDetailsInTheLatestAttempt() {
        withIsolatedDiagnostics { diagnostics, directory ->
            val endpoint = "http://192.0.2.15/messages"
            val raw = " \n{\"format\":\"us\",\"data\":[592]}\n "
            val parser = assertThrows(RemoSignalParseException::class.java) { RemoSignal.parse(raw) }
            val response = RemoHttpResponse("GET", 200, "application/json", "Remo/test", raw)
            diagnostics.recordReceiveFailure(endpoint, RemoException("freqがありません。", parser,
                RemoErrorKind.INVALID_RESPONSE, 200, response), RemoHttpResponse("GET", 404, null, "Remo/test", ""))
            val latest = latestAttempt(directory)
            assertEquals("failure", latest.getString("outcome"))
            assertEquals("INVALID_RESPONSE", latest.getString("error_kind"))
            assertEquals(200, latest.getInt("http_status"))
            assertEquals(raw, latest.getString("body"))
            assertTrue(latest.getBoolean("http_response_is_from_failed_request"))
            assertFalse(latest.has("last_http_response"))
            assertEquals("MISSING_FIELD", latest.getString("parser_kind"))
            assertEquals("freq", latest.getString("parser_field"))
        }
    }

    @Test
    fun latestAttemptBoundsOversizedDiagnosticBodiesAtACompleteUtf8Boundary() {
        withIsolatedDiagnostics { diagnostics, directory ->
            val raw = "あ".repeat(DIAGNOSTIC_BODY_LIMIT / 3 + 4)
            diagnostics.recordReceiveResult("http://192.0.2.15/messages", null,
                RemoHttpResponse("GET", 200, "text/plain", "Remo/test", raw))
            val latest = latestAttempt(directory)
            val recorded = latest.getString("body")
            assertTrue(recorded.toByteArray(Charsets.UTF_8).size <= DIAGNOSTIC_BODY_LIMIT)
            assertTrue(raw.startsWith(recorded))
            assertFalse(recorded.contains('\uFFFD'))
            assertTrue(latest.getBoolean("body_truncated"))
            assertEquals(raw.toByteArray(Charsets.UTF_8).size, latest.getInt("received_bytes"))
        }
    }

    @Test
    fun passiveReadRecoversTheLatestAttemptAndReturnsNullForMissingOrCorruptFiles() {
        withIsolatedDiagnostics { diagnostics, directory ->
            assertNull(diagnostics.readLatestReceiveAttempt())
            val endpoint = "http://192.0.2.15/messages"
            diagnostics.recordReceiveAttempt(endpoint)
            val latest = requireNotNull(diagnostics.readLatestReceiveAttempt())
            assertEquals(endpoint, latest.getString("endpoint"))
            assertEquals("started", latest.getString("outcome"))
            val file = File(directory, RemoDiagnostics.RECEIVE_ATTEMPT_FILE)
            val savedBytes = file.readBytes()
            latest.put("outcome", "modified only in memory")
            assertArrayEquals(savedBytes, file.readBytes())
            assertEquals("started", requireNotNull(diagnostics.readLatestReceiveAttempt()).getString("outcome"))
            listOf("not-json", "[]", "{} trailing").forEach { corrupt ->
                file.writeText(corrupt, Charsets.UTF_8)
                assertNull(diagnostics.readLatestReceiveAttempt())
            }
        }
    }

    private fun latestAttempt(directory: File) = JSONObject(File(directory, RemoDiagnostics.RECEIVE_ATTEMPT_FILE).readText(Charsets.UTF_8))

    private fun withIsolatedDiagnostics(action: (RemoDiagnostics, File) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val temporaryDirectory = File(target.cacheDir, "remo-diagnostics-test-${UUID.randomUUID()}")
        assertTrue(temporaryDirectory.mkdirs())
        val isolatedContext = object : ContextWrapper(target) {
            override fun getFilesDir(): File = temporaryDirectory
        }
        try {
            action(RemoDiagnostics(isolatedContext), temporaryDirectory)
        } finally {
            temporaryDirectory.deleteRecursively()
        }
    }

    private companion object { const val DIAGNOSTIC_BODY_LIMIT = 512 * 1024 }
}
