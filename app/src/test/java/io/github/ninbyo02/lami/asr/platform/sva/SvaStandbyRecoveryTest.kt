package io.github.ninbyo02.lami.asr.platform.sva

import io.github.ninbyo02.lami.asr.svaKeywordSearchSamples
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SvaStandbyRecoveryTest {
    @Test fun frequentShortRejectionsCauseFallbackEvenWithLowCpuDutyCycle() {
        val recovery = SvaStandbyRecovery()
        repeat(4) { index ->
            val start = index * 8_000L
            assertFalse(recovery.shouldFallbackAfterRejection(start, start + 500L))
        }
        assertTrue(recovery.shouldFallbackAfterRejection(32_000L, 32_500L))
    }

    @Test fun isolatedRejectionsExpireAndLongCapturesStillTriggerFallback() {
        val recovery = SvaStandbyRecovery()
        repeat(6) { index ->
            val start = index * 61_000L
            assertFalse(recovery.shouldFallbackAfterRejection(start, start + 1_000L))
        }
        recovery.reset()
        assertFalse(recovery.shouldFallbackAfterRejection(0L, 23_000L))
        assertTrue(recovery.shouldFallbackAfterRejection(25_000L, 47_000L))
    }

    @Test fun dspRecoverySurvivesSubsequentStandbyStartsAndCanBeResetBySettings() {
        val recovery = SvaStandbyRecovery()
        recovery.deferDsp(40_000L)
        assertFalse(recovery.canUseDsp(42_000L))
        assertFalse(recovery.canUseDsp(159_999L))
        assertTrue(recovery.canUseDsp(160_000L))
        recovery.deferDsp(160_000L)
        recovery.reset()
        assertTrue(recovery.canUseDsp(161_000L))
    }

    @Test fun dspCaptureCanDetectALaterWakeWordAndLeavesRoomForTheCommandTail() {
        val batchSamples = 5_120
        val keywordEnd = 24_000
        val searchSamples = svaKeywordSearchSamples(keywordEnd)
        assertTrue(searchSamples >= keywordEnd + 19_200 + 32_000)
        assertEquals(0, searchSamples % batchSamples)
        assertEquals(18 * batchSamples, svaKeywordSearchSamples(0))
        assertEquals(18 * batchSamples, svaKeywordSearchSamples(64_000))
    }
}
