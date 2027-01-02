package io.github.ninbyo02.lami.asr.foundation.wake

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordStandbySilenceTest {
    private val detector = WakeWordStandbySilence()
    private val quiet = FloatArray(320) { 0.0008f }
    private val softVoice = FloatArray(320) { if (it % 2 == 0) 0.002f else -0.002f }

    @Test
    fun batchesOnlyAfterSustainedNearSilence() {
        repeat(319) { assertFalse(detector.isSustainedQuiet(quiet)) }
        repeat(8) { assertTrue(detector.isSustainedQuiet(quiet)) }
        assertFalse(detector.isSustainedQuiet(softVoice))
        assertFalse(detector.isSustainedQuiet(quiet))
    }

    @Test
    fun weakSpeechBreaksTheQuietInterval() {
        repeat(319) { assertFalse(detector.isSustainedQuiet(quiet)) }
        assertFalse(detector.isSustainedQuiet(softVoice))
        repeat(319) { assertFalse(detector.isSustainedQuiet(quiet)) }
        assertTrue(detector.isSustainedQuiet(quiet))
    }

    @Test
    fun briefOnsetResumesEvenWhenFrameAverageIsQuiet() {
        repeat(320) { detector.isSustainedQuiet(quiet) }
        val onset = quiet.copyOf().apply { this[41] = -0.009f }
        assertFalse(detector.isSustainedQuiet(onset))
    }

    @Test
    fun usesTheMeasuredQuietLevelToPickUpAnEspeciallyWeakOnset() {
        val roomTone = FloatArray(320) { 0.000025f }
        val onset = FloatArray(320) { 0.0002f }
        repeat(320) { detector.isSustainedQuiet(roomTone) }
        assertFalse(detector.isSustainedQuiet(onset))
    }
}
