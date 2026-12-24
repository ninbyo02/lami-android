package io.github.ninbyo02.lami.asr.foundation.wake

import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordStandbySilence.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class WakeWordStandbySilenceTest {
    private val gate = WakeWordStandbySilence()
    private val quiet = FloatArray(320) { 0.0008f }
    private val softVoice = FloatArray(320) { if (it % 2 == 0) 0.002f else -0.002f }

    @Test
    fun skipsOnlyAfterTwoSecondsOfSustainedNearSilence() {
        repeat(99) { assertEquals(Action.FEED, gate.accept(quiet)) }
        repeat(300) { assertEquals(Action.SKIP, gate.accept(quiet)) }
        assertEquals(Action.RESUME, gate.accept(softVoice))
        assertEquals(Action.FEED, gate.accept(quiet))
    }

    @Test
    fun weakSpeechBreaksTheQuietInterval() {
        repeat(99) { assertEquals(Action.FEED, gate.accept(quiet)) }
        assertEquals(Action.FEED, gate.accept(softVoice))
        repeat(99) { assertEquals(Action.FEED, gate.accept(quiet)) }
        assertEquals(Action.SKIP, gate.accept(quiet))
    }

    @Test
    fun briefOnsetResumesEvenWhenFrameAverageIsQuiet() {
        repeat(100) { gate.accept(quiet) }
        val onset = quiet.copyOf().apply { this[41] = -0.009f }
        assertEquals(Action.RESUME, gate.accept(onset))
        assertEquals(Action.FEED, gate.accept(softVoice))
    }
}
