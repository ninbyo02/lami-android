package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class RemoteControlPlannerFailureTest {
    @Test fun diagnosticFieldsOnlyAcceptBoundedIdentifiersAndNeverUseTheCauseAsTheirMessage() {
        val cause = IllegalArgumentException("secret /private/model response prompt")
        val valid = RemoteControlPlannerException(RemoteControlPlannerFailureCategory.INFERENCE_FAILURE,
            "QUALCOMM_QNN_NPU", "npu_generation_failed", cause)
        assertEquals("QUALCOMM_QNN_NPU", valid.backend)
        assertEquals("npu_generation_failed", valid.safeReasonCode)
        assertEquals("Remote control planner failed", valid.message)
        assertSame(cause, valid.cause)
        listOf("/private/model", "NPU\ncredential", "A".repeat(41), "https://server/token").forEach { unsafe ->
            val failure = RemoteControlPlannerException(RemoteControlPlannerFailureCategory.INFERENCE_FAILURE, unsafe, unsafe, cause)
            assertNull(failure.backend)
            assertEquals("planner_failure", failure.safeReasonCode)
            assertFalse(failure.message.orEmpty().contains(unsafe))
        }
    }

    @Test fun normalizationOnlyRemovesOneRecognizedCompleteOuterWrapper() {
        val json = "{\"tool\":\"list_devices\",\"arguments\":{}}"
        assertEquals(json, normalizeRemoteControlPlannerJson(" \n$json\n "))
        assertEquals(json, normalizeRemoteControlPlannerJson("```json\n$json\n```"))
        assertEquals(json, normalizeRemoteControlPlannerJson("```\r\n$json\r\n```"))
        // Plain text is not searched or extracted; the caller's JSON parser will reject it.
        val prose = "Plan: $json"
        assertEquals(prose, normalizeRemoteControlPlannerJson(prose))
        listOf("```yaml\n$json\n```", "```json\n$json", "```json\n$json\n```\n```json\n$json\n```",
            "```json\n```\n$json\n```", "```json\n$json\n```\nDone").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { normalizeRemoteControlPlannerJson(invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) { normalizeRemoteControlPlannerJson(" ".repeat(16_385)) }
    }
}
