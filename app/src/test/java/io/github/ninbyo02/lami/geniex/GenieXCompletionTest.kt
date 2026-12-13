package io.github.ninbyo02.lami.geniex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GenieXCompletionTest {
    @Test fun sdkLengthTerminationMustNotBecomeNormalCompletion() {
        val result = genieXCompletion("length", 1900, 256, 256)
        assertEquals("length", result.finishReason)
        val stats = result.toInferenceStats()
        assertEquals(256, stats.outputTokens)
        assertEquals(1900, stats.inputTokens)
        assertEquals(2156, stats.totalTokens)
        assertEquals("length", stats.finishReason)
    }

    @Test fun nativeEosEndsShortAnswersWithoutFillingTheNewBudget() {
        assertEquals("stop", genieXCompletion("eos", 40, 12, GENIEX_CHAT_MAX_OUTPUT_TOKENS).finishReason)
        assertEquals("stop", genieXCompletion("stop_sequence", 40, 12, GENIEX_CHAT_MAX_OUTPUT_TOKENS).finishReason)
    }

    @Test fun missingReasonUsesActualTokenCeilingWithoutGuessingAtPunctuation() {
        assertEquals("length", genieXCompletion(null, 800, 1536, 1536).finishReason)
        assertNull(genieXCompletion(null, 800, 500, 1536).finishReason)
        assertEquals("unknown", genieXCompletion("unknown", 800, 500, 1536).finishReason)
    }

    @Test fun explicitNativeStopIsNotOverriddenByTokenCount() {
        assertEquals("stop", genieXCompletion("eos", 800, 1536, 1536).finishReason)
        assertEquals("context_length", genieXCompletion("context_length", 4000, 80, 1536).finishReason)
    }

    @Test fun absentAndOutOfRangeUsageRemainsAbsent() {
        val stats = genieXCompletion(null, -1, Long.MAX_VALUE, 1536).toInferenceStats()
        assertNull(stats.inputTokens)
        assertNull(stats.outputTokens)
        assertNull(stats.totalTokens)
        assertNull(genieXCompletion(null, null, null, 1536).toInferenceStats().tokenCountMode)
    }

    @Test fun exactTokenRateUsesNativeDecodeTime() {
        val stats = genieXCompletion("eos", 40, 12, 1536, decodeTimeMs = 600.5).toInferenceStats()

        assertEquals(600_500_000L, stats.generationDurationNs)
        assertEquals(20.0, requireNotNull(stats.tokensPerSecond), 0.02)
        assertNull(genieXCompletion("eos", 40, 12, 1536, decodeTimeMs = 0.0).toInferenceStats().tokensPerSecond)
    }
}
