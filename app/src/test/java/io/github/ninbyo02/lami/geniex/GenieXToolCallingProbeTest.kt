package io.github.ninbyo02.lami.geniex

import io.github.ninbyo02.lami.viewmodels.ToolProbeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class GenieXToolCallingProbeTest {
    @Test
    fun `verifies one native Gemma E4B call and exact challenge`() {
        val call = """<|tool_call>call:lami_check_tool{challenge:<|"|>check-12345<|"|>}<tool_call|>"""

        assertNull(genieXToolCallFailure(call, "check-12345"))
        assertNull(genieXToolCallFailure("<|channel>thought\nUse the test tool.<channel|>$call<|tool_response>", "check-12345"))
        assertEquals(ToolProbeResult.INVALID_CALL, genieXToolCallFailure(call, "check-99999"))
        assertEquals(ToolProbeResult.INVALID_CALL, genieXToolCallFailure(call + call, "check-12345"))
        assertEquals(ToolProbeResult.INVALID_CALL, genieXToolCallFailure(call.removeSuffix("<tool_call|>"), "check-12345"))
        assertEquals(
            ToolProbeResult.INVALID_CALL,
            genieXToolCallFailure(call.replace("lami_check_tool", "unregistered_tool"), "check-12345"),
        )
    }

    @Test
    fun `requires the structured native envelope and schema for a JSON tool frame`() {
        val call = """{"name":"lami_check_tool","arguments":{"challenge":"check-12345"}}"""

        assertNull(genieXToolCallFailure("<tool_call>$call</tool_call><|im_end|>", "check-12345"))
        assertEquals(ToolProbeResult.NO_CALL, genieXToolCallFailure(call, "check-12345"))
        assertEquals(
            ToolProbeResult.INVALID_CALL,
            genieXToolCallFailure("<tool_call>${call.replace("\"check-12345\"", "12345")}</tool_call>", "check-12345"),
        )
        assertEquals(
            ToolProbeResult.INVALID_CALL,
            genieXToolCallFailure("<tool_call>${call.replace("\"challenge\"", "\"extra\":true,\"challenge\"")}</tool_call>", "check-12345"),
        )
        assertEquals(ToolProbeResult.NO_CALL, genieXToolCallFailure("I called lami_check_tool.", "check-12345"))
    }

    @Test
    fun `requires the fresh synthetic result as final output`() {
        assertTrue(usesGenieXToolResult("PASS-654321", "PASS-654321"))
        assertTrue(usesGenieXToolResult("\"PASS-654321\".<turn|>", "PASS-654321"))
        assertFalse(usesGenieXToolResult("PASS-654320", "PASS-654321"))
        assertFalse(usesGenieXToolResult("The tool did not return PASS-654321.", "PASS-654321"))
        assertFalse(usesGenieXToolResult("<|channel>thought\nPASS-654321<channel|>Other", "PASS-654321"))
    }
}
