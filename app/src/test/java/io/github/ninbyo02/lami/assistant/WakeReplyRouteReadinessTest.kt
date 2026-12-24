package io.github.ninbyo02.lami.assistant

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import io.github.ninbyo02.lami.tts.PcmRouteReadiness
import io.github.ninbyo02.lami.tts.voicePcmUsage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WakeReplyRouteReadinessTest {
    @Test
    fun wiredWakeReplyUsesTheSameMediaUsageAsChatSpeech() {
        val chatUsage = voicePcmUsage(null, communicationUsage = false)
        assertEquals(AudioAttributes.USAGE_MEDIA, chatUsage)
        for (type in listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET)) {
            assertEquals(chatUsage, voicePcmUsage(type, communicationUsage = false))
            assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION,
                voicePcmUsage(type, communicationUsage = true))
        }
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION,
            voicePcmUsage(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, communicationUsage = true))
        assertEquals(chatUsage, voicePcmUsage(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, communicationUsage = false))
    }

    @Test
    fun bluetoothHandoffMustSettleAgainAfterScoDisconnects() {
        val readiness = PcmRouteReadiness()
        assertFalse(readiness.observe(7, 240, 0, 450L))
        assertFalse(readiness.observe(7, 8_640, 350, 450L))
        assertFalse(readiness.observe(null, 8_640, 360, 450L))
        assertFalse(readiness.observe(7, 9_600, 600, 450L))
        assertFalse(readiness.observe(7, 19_200, 1_000, 450L))
        assertTrue(readiness.observe(7, 20_400, 1_050, 450L))
    }

    @Test
    fun timeAloneCannotEstablishAPlayingRoute() {
        val readiness = PcmRouteReadiness()
        assertFalse(readiness.observe(2, 0, 0, 60L))
        assertFalse(readiness.observe(2, 240, 20, 60L))
        assertFalse(readiness.observe(2, 240, 200, 60L))
        assertTrue(readiness.observe(2, 1_680, 260, 60L))
        assertFalse(readiness.observe(3, 1_920, 270, 60L))
    }

    @Test
    fun mediaWaitsForTheA2dpHandoffAndItsMutedStartupPeriod() {
        val readiness = PcmRouteReadiness()
        assertFalse(readiness.observe(null, 12_000, 500, 350L))
        assertFalse(readiness.observe(8, 16_800, 700, 350L))
        assertFalse(readiness.observe(8, 22_800, 950, 350L))
        assertTrue(readiness.observe(8, 25_200, 1_050, 350L))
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
