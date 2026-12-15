package io.github.ninbyo02.lami.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveBackchannelPcmTest {
    @Test fun trimsPaddingAndFadesEdgesWithoutChangingThePreparedClip() {
        val samples = FloatArray(48_000)
        samples.fill(0.2f, 20_000, 25_000)
        val clip = liveBackchannelPcm(samples)
        assertNotNull(clip)
        assertTrue(clip!!.size < 7_000)
        assertEquals(0.2f, clip[clip.size / 2], 0f)
        assertEquals(0f, clip.first(), 0f)
        assertEquals(0f, clip.last(), 0f)
        assertEquals(0.2f, samples[20_000], 0f)
    }

    @Test fun rejectsLongWordsRatherThanCuttingThemOff() {
        assertNull(liveBackchannelPcm(FloatArray(48_000) { 0.1f }))
        assertNotNull(liveBackchannelPcm(FloatArray(12_000) { 0.1f }))
    }

    @Test fun anAnnouncementCanUseALongerWholeClip() {
        val samples = FloatArray(48_000) { 0.1f }
        assertNull(liveBackchannelPcm(samples))
        assertEquals(samples.size, liveBackchannelPcm(samples, LIVE_ANNOUNCEMENT_CLIP_MS)?.size)
        assertNull(liveBackchannelPcm(FloatArray(58_000) { 0.1f }, LIVE_ANNOUNCEMENT_CLIP_MS))
    }

    @Test fun silentAndInvalidSynthesisCannotBeCached() {
        for (samples in listOf(floatArrayOf(), FloatArray(1_000), floatArrayOf(Float.NaN),
            floatArrayOf(Float.POSITIVE_INFINITY), floatArrayOf(1.1f))) {
            assertNull(liveBackchannelPcm(samples))
        }
    }
}
