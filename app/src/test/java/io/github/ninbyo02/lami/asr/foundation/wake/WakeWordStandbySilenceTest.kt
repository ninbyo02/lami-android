package io.github.ninbyo02.lami.asr.foundation.wake

import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordStandbySilence.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordStandbySilenceTest {
    private val gate = WakeWordStandbySilence(decodeStrideSamples = 16 * 320)
    private val quiet = FloatArray(320) { 0.0008f }
    private val softVoice = FloatArray(320) { if (it % 2 == 0) 0.002f else -0.002f }

    @Test
    fun skipsOnlyAfterSustainedNearSilenceAndKeepsShortPausesIntact() {
        repeat(319) { assertEquals(Action.Feed, gate.accept(quiet)) }
        repeat(8) { assertEquals(Action.Skip, gate.accept(quiet)) }
        assertEquals(Action.Resume(8 * 320), gate.accept(softVoice))
        assertEquals(Action.Feed, gate.accept(quiet))
    }

    @Test
    fun weakSpeechBreaksTheQuietInterval() {
        repeat(319) { assertEquals(Action.Feed, gate.accept(quiet)) }
        assertEquals(Action.Feed, gate.accept(softVoice))
        repeat(319) { assertEquals(Action.Feed, gate.accept(quiet)) }
        assertEquals(Action.Skip, gate.accept(quiet))
    }

    @Test
    fun briefOnsetResumesEvenWhenFrameAverageIsQuiet() {
        repeat(320) { gate.accept(quiet) }
        val onset = quiet.copyOf().apply { this[41] = -0.009f }
        assertEquals(Action.Resume(320), gate.accept(onset))
        assertEquals(Action.Feed, gate.accept(softVoice))
    }

    @Test
    fun usesTheMeasuredQuietLevelToPickUpAnEspeciallyWeakOnset() {
        val roomTone = FloatArray(320) { 0.000025f }
        val onset = FloatArray(320) { 0.0002f }
        repeat(320) { gate.accept(roomTone) }
        assertEquals(Action.Resume(320), gate.accept(onset))
    }

    @Test
    fun boundsReplayAndDropsOnlyWholeDecoderStrides() {
        repeat(319) { assertEquals(Action.Feed, gate.accept(quiet)) }
        val skippedFrames = 30_013
        repeat(skippedFrames) { assertEquals(Action.Skip, gate.accept(quiet)) }
        val replay = gate.accept(softVoice) as Action.Resume
        assertTrue(replay.replaySamples in (256 * 320) until (272 * 320))
        assertEquals(0, (skippedFrames * 320 - replay.replaySamples) % (16 * 320))
    }
}
