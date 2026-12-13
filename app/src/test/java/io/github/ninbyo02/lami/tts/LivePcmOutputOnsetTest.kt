package io.github.ninbyo02.lami.tts

import org.junit.Assert.*
import org.junit.Test

class LivePcmOutputOnsetTest {
    @Test fun leadingSilenceIsNotOutputOnset() {
        val onset = LivePcmOutputOnset()
        onset.queued(floatArrayOf(0f, 0f, 0.2f, 0.1f), 0)
        assertFalse(onset.presented(0))
        assertFalse(onset.presented(2))
        assertTrue(onset.presented(3))
        assertFalse(onset.presented(4))
    }
    @Test fun silenceAndSubThresholdNoiseNeverReportVoice() {
        val onset = LivePcmOutputOnset()
        onset.queued(floatArrayOf(0f, 0.0001f, -0.0001f), 0)
        assertFalse(onset.presented(100))
    }
    @Test fun laterVoicedChunkUsesItsAbsoluteFrameOffset() {
        val onset = LivePcmOutputOnset()
        onset.queued(FloatArray(100), 0)
        onset.queued(floatArrayOf(0f, -0.3f), 100)
        onset.queued(floatArrayOf(1f), 102)
        assertFalse(onset.presented(101))
        assertTrue(onset.presented(102))
    }
    @Test fun availablePresentationTimestampMustAlsoPassTheFirstVoiceFrame() {
        val onset = LivePcmOutputOnset()
        onset.queued(floatArrayOf(0.1f), 10)
        assertFalse(onset.presented(20, 10))
        assertFalse(onset.presented(10, 20))
        assertTrue(onset.presented(20, 11))
    }
    @Test fun unavailableTimestampFallsBackToPlaybackHead() {
        val onset = LivePcmOutputOnset()
        onset.queued(floatArrayOf(0.1f), 0)
        assertTrue(onset.presented(1, null))
    }
}
