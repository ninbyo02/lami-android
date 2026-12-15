package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTurnComparisonCaptureTest {
    @Test fun keepsOnlyTheLatestCompletePcmSamplesAcrossReadBoundaries() {
        val pcm = LiveTurnPcmTail(ByteArray(6))
        pcm.append(byteArrayOf(0), 1)
        assertTrue(pcm.snapshot().isEmpty())
        pcm.append(byteArrayOf(1, 2, 3, 4, 5, 6), 6)
        assertArrayEquals(byteArrayOf(2, 3, 4, 5), pcm.snapshot())
        pcm.append(byteArrayOf(7, 8, 9), 1)
        assertArrayEquals(byteArrayOf(2, 3, 4, 5, 6, 7), pcm.snapshot())
        pcm.append(ByteArray(13) { (8 + it).toByte() }, 13)
        assertArrayEquals(byteArrayOf(16, 17, 18, 19), pcm.snapshot())
        pcm.clear()
        assertTrue(pcm.snapshot().isEmpty())
        pcm.append(byteArrayOf(21, 22), 2)
        assertArrayEquals(byteArrayOf(21, 22), pcm.snapshot())
    }

    @Test fun comparesDecisionsFromTheSamePauseAndPublishesOnlyOnce() {
        val probe = Probe()
        probe.capture.paused(1_000, byteArrayOf(1, 2))
        probe.predictions.single()(LiveTurnPrediction(0.72f, 1_080))
        probe.capture.legacyEnded(1_650)
        probe.capture.legacyEnded(1_690)
        assertEquals(LiveTurnPauseObservation(false, 650, 80, 0.72f), probe.observed.single())
    }

    @Test fun countsAnEarlyCandidateOnlyWhenSpeechResumesAfterAnEndPrediction() {
        val probe = Probe()
        probe.capture.paused(1_000, byteArrayOf(1, 2))
        probe.predictions.last()(LiveTurnPrediction(0.73f, 1_070))
        probe.capture.resumed(1_300)
        probe.capture.paused(2_000, byteArrayOf(3, 4))
        probe.predictions.last()(LiveTurnPrediction(0.5f, 2_020))
        probe.capture.resumed(2_250)
        probe.capture.paused(3_000, byteArrayOf(5, 6))
        probe.predictions.last()(LiveTurnPrediction(0.14f, 3_100))
        probe.capture.legacyEnded(3_650)
        val stats = probe.observed.fold(LiveTurnComparisonSnapshot(), LiveTurnComparisonSnapshot::record)
        assertEquals(3, stats.classified)
        assertEquals(2, stats.continuations)
        assertEquals(1, stats.earlyCandidates)
        assertEquals(probe.observed.last(), stats.lastEndpoint)
    }

    @Test fun ignoresStaleResultsAndPredictionsThatArriveAfterSpeechResumes() {
        val probe = Probe()
        probe.capture.paused(100, byteArrayOf(1, 2))
        probe.capture.resumed(250)
        probe.capture.paused(500, byteArrayOf(3, 4))
        probe.predictions.first()(LiveTurnPrediction(0.92f, 600))
        probe.predictions.last()(LiveTurnPrediction(0.99f, 710))
        probe.capture.legacyEnded(700)
        assertEquals(listOf(null, null), probe.observed.map { it.probability })
        assertEquals(200L, probe.observed.last().legacyDelayMs)
    }

    @Test fun emptyOrDiscardedAudioDoesNotProduceATimingComparison() {
        val probe = Probe()
        probe.capture.paused(100, byteArrayOf())
        assertTrue(probe.predictions.isEmpty())
        probe.capture.paused(500, byteArrayOf(1, 2))
        probe.capture.discardPause()
        probe.predictions.single()(LiveTurnPrediction(0.8f, 580))
        probe.capture.legacyEnded(650)
        assertNull(probe.observed.firstOrNull())
    }

    @Test fun extendedPausesKeepTheOrdinaryCutoffVisibleAndCountActualResumptions() {
        val probe = Probe()
        probe.capture.paused(1_000, byteArrayOf(1, 2))
        val prediction = LiveTurnPrediction(0.1f, 1_050)
        probe.predictions.last()(prediction)
        assertNull(probe.capture.predictionForPause(999))
        assertEquals(prediction, probe.capture.predictionForPause(1_000))
        probe.capture.beginExtraWait(1_650)
        probe.capture.beginExtraWait(1_700)
        probe.capture.legacyEnded(2_500)
        assertNull(probe.capture.predictionForPause(1_000))
        assertEquals(LiveTurnPauseObservation(false, 650, 50, 0.1f, extraWaitMs = 850), probe.observed.single())

        probe.capture.paused(3_000, byteArrayOf(1, 2))
        probe.predictions.last()(LiveTurnPrediction(0.22f, 3_050))
        probe.capture.beginExtraWait(3_650)
        probe.capture.resumed(4_100)
        val stats = probe.observed.fold(LiveTurnComparisonSnapshot(), LiveTurnComparisonSnapshot::record)
        assertEquals(2, stats.extendedPauses)
        assertEquals(1, stats.resumedAfterExtension)
        assertEquals(450L, probe.observed.last().extraWaitMs)
    }

    @Test fun anEarlyEndReportsTheUsualDeadlineAndOnlyTheCurrentPredictionCanRescheduleIt() {
        val probe = Probe()
        var rescheduled = 0
        probe.capture.paused(1_000, byteArrayOf(1, 2)) { rescheduled++ }
        probe.capture.resumed(1_120)
        probe.capture.paused(2_000, byteArrayOf(3, 4)) { rescheduled++ }
        probe.predictions.first()(LiveTurnPrediction(0.98f, 2_050))
        assertEquals(0, rescheduled)
        probe.predictions.last()(LiveTurnPrediction(0.98f, 2_100))
        assertEquals(1, rescheduled)
        probe.capture.legacyEnded(2_410, plannedEndAtMs = 2_650)
        assertEquals(LiveTurnPauseObservation(false, 650, 100, 0.98f, shortenedByMs = 240), probe.observed.last())
        assertEquals(1, probe.observed.fold(LiveTurnComparisonSnapshot(), LiveTurnComparisonSnapshot::record).shortenedPauses)
    }

    private class Probe {
        val predictions = mutableListOf<(LiveTurnPrediction) -> Unit>()
        val observed = mutableListOf<LiveTurnPauseObservation>()
        val capture = LiveTurnComparisonCapture(
            request = { _, accept -> predictions += accept },
            report = { observed += it },
        )
    }
}
