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
        assertFalse(recovery.retryScheduled)
        recovery.deferDsp(40_000L)
        assertTrue(recovery.retryScheduled)
        assertFalse(recovery.canUseDsp(42_000L))
        assertFalse(recovery.beginDspAttempt(42_000L))
        assertFalse(recovery.canUseDsp(159_999L))
        assertTrue(recovery.canUseDsp(160_000L))
        assertTrue(recovery.beginDspAttempt(160_000L))
        assertFalse(recovery.retryScheduled)
        recovery.deferDsp(160_000L)
        recovery.reset()
        assertTrue(recovery.canUseDsp(161_000L))
        assertFalse(recovery.retryScheduled)
    }

    @Test fun continuousCpuStandbyRetriesDspOnlyAfterCooldownAndQuietAudio() {
        val recovery = SvaStandbyRecovery()
        recovery.deferDsp(0L)
        var now = 119_000L
        val retry = SvaQuietRetry { recovery.retryScheduled && recovery.canUseDsp(now) }
        val quiet = FloatArray(320) { 0.001f }.apply { this[0] = 0.008f }
        val speech = FloatArray(320) { 0.004f }
        repeat(75) { assertFalse(retry.accept(quiet)) }
        now = 120_000L
        repeat(74) { assertFalse(retry.accept(quiet)) }
        assertFalse(retry.accept(speech))
        repeat(74) { assertFalse(retry.accept(quiet)) }
        assertTrue(retry.accept(quiet))
        assertTrue(recovery.beginDspAttempt(now))
        repeat(75) { assertFalse(retry.accept(quiet)) }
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
