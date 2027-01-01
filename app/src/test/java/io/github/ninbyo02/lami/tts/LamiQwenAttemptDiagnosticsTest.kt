package io.github.ninbyo02.lami.tts

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class LamiQwenAttemptDiagnosticsTest {
    @Test
    fun disabledAttemptsAllocateNoRetainedDiagnostics() {
        val diagnostics = LamiQwenAttemptDiagnostics()
        val timing = diagnostics.begin { error("Disabled collection must not read the scheduler") }
        diagnostics.recordInput(timing, intArrayOf(11), emptyList())
        diagnostics.recordFirstScores(timing, floatArrayOf(2f), floatArrayOf(3f))
        diagnostics.recordFrame(timing, longArrayOf(4L))
        diagnostics.finish(timing, "eos")

        assertNull(timing.details)
        assertNull(diagnostics.latestTiming)
        val disabled = JSONObject()
        diagnostics.appendTo(disabled) { error("Reading while disabled must not read the scheduler") }
        assertEquals(0, disabled.length())

        diagnostics.setEnabled(true)
        assertEmptyAttempt(snapshot(diagnostics))
    }

    @Test
    fun enabledAttemptsRecordIndependentCopies() {
        val diagnostics = LamiQwenAttemptDiagnostics()
        diagnostics.setEnabled(true)
        val timing = diagnostics.begin { JSONObject().put("worker", "generation") }
        val tokenIds = intArrayOf(25, 31)
        val hidden = floatArrayOf(2f)
        val logits = floatArrayOf(3f)
        val codes = longArrayOf(4L, 5L)
        diagnostics.recordInput(timing, tokenIds, listOf(floatArrayOf(1f, -0f), floatArrayOf(2.5f, -3f)))
        diagnostics.recordFirstScores(timing, hidden, logits)
        diagnostics.recordFrame(timing, codes)
        timing.eosNs = timing.startedNs + 1_000_000L
        diagnostics.finish(timing, "eos")
        tokenIds.fill(0)
        hidden.fill(0f)
        logits.fill(0f)
        codes.fill(0L)

        val report = snapshot(diagnostics)
        assertEquals("eos", report.getString("last_attempt_status"))
        assertEquals(1, report.getInt("last_attempt_frames"))
        assertEquals(5L, report.getJSONArray("last_attempt_codes").getJSONArray(0).getLong(1))
        assertEquals(25, report.getJSONArray("last_attempt_token_ids").getInt(0))
        assertEquals("858aadf5f0978ed95958f91e8cb5609331f9d24f59ca1fbfce57fb10f8d7e2cd",
            report.getString("last_attempt_prefill_sha256_f32le"))
        assertEquals(2.0, report.getJSONArray("last_attempt_first_hidden").getDouble(0), 0.0)
        assertEquals(3.0, report.getJSONArray("last_attempt_first_main_logits").getDouble(0), 0.0)
        val segment = report.getJSONArray("recent_attempt_timings").getJSONObject(0)
        assertEquals("generation", segment.getJSONObject("generation_scheduler").getString("worker"))
        assertEquals(1.0, segment.getDouble("codec_eos_ms"), 0.0)
    }

    @Test
    fun disableClearsHistoryAndRejectsWritesFromAnEarlierAttempt() {
        val diagnostics = LamiQwenAttemptDiagnostics()
        diagnostics.setEnabled(true)
        val first = diagnostics.begin(::JSONObject)
        val inFlight = diagnostics.begin(::JSONObject)
        diagnostics.recordInput(inFlight, intArrayOf(6), listOf(floatArrayOf(1f)))

        diagnostics.setEnabled(false)
        assertNull(first.details)
        assertNull(inFlight.details)
        assertNull(diagnostics.latestTiming)
        assertEquals(0, snapshot(diagnostics).length())
        diagnostics.setEnabled(true)
        diagnostics.recordFrame(inFlight, longArrayOf(9L))
        assertEmptyAttempt(snapshot(diagnostics))

        val next = diagnostics.begin(::JSONObject)
        diagnostics.recordFrame(next, longArrayOf(12L))
        diagnostics.recordFrame(inFlight, longArrayOf(15L))
        diagnostics.finish(inFlight, "eos")
        val report = snapshot(diagnostics)
        assertEquals("generating", report.getString("last_attempt_status"))
        assertEquals(1, report.getInt("last_attempt_frames"))
        assertEquals(12L, report.getJSONArray("last_attempt_codes").getJSONArray(0).getLong(0))
    }

    @Test
    fun closeClearsRetainedDetailsAndPreventsFurtherOptIn() {
        val diagnostics = LamiQwenAttemptDiagnostics()
        diagnostics.setEnabled(true)
        val previous = diagnostics.begin(::JSONObject)
        diagnostics.recordInput(previous, intArrayOf(6), listOf(floatArrayOf(1f)))

        diagnostics.close()
        diagnostics.setEnabled(true)
        val afterClose = diagnostics.begin { error("A closed collector must stay disabled") }
        diagnostics.recordFrame(previous, longArrayOf(9L))
        assertNull(previous.details)
        assertNull(afterClose.details)
        assertNull(diagnostics.latestTiming)
        assertFalse(snapshot(diagnostics).has("last_attempt_token_ids"))
    }

    private fun snapshot(diagnostics: LamiQwenAttemptDiagnostics): JSONObject =
        JSONObject().also { diagnostics.appendTo(it, ::JSONObject) }

    private fun assertEmptyAttempt(report: JSONObject) {
        assertEquals("not_started", report.getString("last_attempt_status"))
        assertEquals(0, report.getInt("last_attempt_frames"))
        assertEquals(0, report.getJSONArray("last_attempt_token_ids").length())
        assertEquals(0, report.getJSONArray("recent_attempt_timings").length())
    }
}
