package io.github.ninbyo02.lami.geniex

import io.github.ninbyo02.lami.viewmodels.ToolProbeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GenieXToolCallingParserInstrumentedTest {
    @Test
    fun nativeToolEnvelopesCompileAndMatchOnAndroid() {
        val gemma = """<|tool_call>call:lami_check_tool{challenge:<|"|>test-123<|"|>}<tool_call|>"""
        val hermes = """<tool_call>{"name":"lami_check_tool","arguments":{"challenge":"test-123"}}</tool_call>"""
        assertNull(genieXToolCallFailure(gemma, "test-123"))
        assertNull(genieXToolCallFailure(hermes, "test-123"))
        assertEquals(ToolProbeResult.INVALID_CALL, genieXToolCallFailure(gemma, "wrong-reference"))
    }
}
