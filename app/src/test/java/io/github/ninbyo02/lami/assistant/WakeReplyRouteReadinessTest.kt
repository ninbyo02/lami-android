package io.github.ninbyo02.lami.assistant

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WakeReplyRouteReadinessTest {
    @Test
    fun bluetoothHandoffMustSettleAgainAfterScoDisconnects() {
        val readiness = WakeReplyRouteReadiness()
        assertFalse(readiness.observe(7, true, 240, 0))
        assertFalse(readiness.observe(7, true, 8_640, 350))
        assertFalse(readiness.observe(null, false, 8_640, 360))
        assertFalse(readiness.observe(7, true, 9_600, 600))
        assertFalse(readiness.observe(7, true, 19_200, 1_000))
        assertTrue(readiness.observe(7, true, 20_400, 1_050))
    }

    @Test
    fun timeAloneCannotEstablishAPlayingRoute() {
        val readiness = WakeReplyRouteReadiness()
        assertFalse(readiness.observe(2, false, 0, 0))
        assertFalse(readiness.observe(2, false, 240, 20))
        assertFalse(readiness.observe(2, false, 240, 200))
        assertTrue(readiness.observe(2, false, 1_680, 260))
        assertFalse(readiness.observe(3, false, 1_920, 270))
    }

    @Test
    fun slowSynthesisReturnsWithoutWaitingForTheWholeModelLoad() = runTest {
        val samples = prepareWakeAcknowledgement {
            delay(5_000L)
            floatArrayOf(0.2f)
        }
        assertNull(samples)
        assertTrue(testScheduler.currentTime < 5_000L)
    }
}
