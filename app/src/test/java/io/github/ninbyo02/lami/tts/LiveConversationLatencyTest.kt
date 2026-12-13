package io.github.ninbyo02.lami.tts

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LiveConversationLatencyTest {
    private var now = 1_200L
    private val latency = LiveConversationLatency { now }
    private fun report() = checkNotNull(latency.snapshot.value)
    private fun duration(metric: LiveLatencyMetric) = report().durationsMs[metric]
    private fun begin(audio: Boolean = true, anchor: Long? = 1_000L) = latency.begin(anchor, audio).also {
        it.mark("question_accepted", now)
    }

    @Test fun separatesRecognitionPreparationGenerationAndPlayback() {
        val turn = begin()
        turn.beginPhase(LiveLatencyPhase.ANSWERING, 1_300)
        turn.mark("answer_first_token", 1_500)
        turn.mark("tts_prepare_start", 1_600)
        turn.mark("tts_prepare_end", 1_700)
        turn.mark("tts_synthesis_start", 1_700)
        turn.mark("tts_first_pcm", 1_900)
        turn.mark("audio_track_play", 1_920)
        assertFalse(report().outputObserved)
        assertNull(duration(LiveLatencyMetric.OUTPUT_START))
        turn.mark("audio_presented", 2_050)
        turn.mark("inference_finished", 2_100)
        turn.mark("answer_ready", 2_150)
        turn.mark("audio_track_drained", 2_500, underruns = 2)
        turn.mark("tts_finished", 2_500, status = "local_complete")
        assertEquals(200L, duration(LiveLatencyMetric.RECOGNITION))
        assertEquals(100L, duration(LiveLatencyMetric.PREPARATION))
        assertEquals(800L, duration(LiveLatencyMetric.ANSWER))
        assertEquals(200L, duration(LiveLatencyMetric.FIRST_TOKEN))
        assertEquals(100L, duration(LiveLatencyMetric.VOICE_PREPARATION))
        assertEquals(200L, duration(LiveLatencyMetric.VOICE_SYNTHESIS))
        assertEquals(150L, duration(LiveLatencyMetric.OUTPUT_WAIT))
        assertEquals(1_050L, duration(LiveLatencyMetric.OUTPUT_START))
        assertEquals(1_150L, duration(LiveLatencyMetric.ANSWER_READY))
        assertEquals(2, report().underruns)
        assertEquals(LiveLatencyStatus.COMPLETED, report().status)
    }

    @Test fun accumulatesRetriedSearchAndAnswerButUsesLatestFirstToken() {
        val turn = begin()
        turn.beginPhase(LiveLatencyPhase.OBSERVING, 1_300)
        turn.beginPhase(LiveLatencyPhase.SEARCHING, 1_400)
        turn.beginPhase(LiveLatencyPhase.ANSWERING, 1_700)
        turn.mark("answer_first_token", 1_800)
        turn.beginPhase(LiveLatencyPhase.SEARCHING, 1_900)
        turn.beginPhase(LiveLatencyPhase.ANSWERING, 2_300)
        assertNull(duration(LiveLatencyMetric.FIRST_TOKEN))
        turn.mark("answer_first_token", 2_550)
        turn.mark("inference_finished", 2_900)
        assertEquals(100L, duration(LiveLatencyMetric.OBSERVATION))
        assertEquals(700L, duration(LiveLatencyMetric.SEARCH))
        assertEquals(800L, duration(LiveLatencyMetric.ANSWER))
        assertEquals(250L, duration(LiveLatencyMetric.FIRST_TOKEN))
        assertEquals(2, report().searchAttempts)
        assertEquals(2, report().answerAttempts)
    }

    @Test fun unknownBoundaryOmitsOverallTimesInsteadOfShowingZero() {
        val turn = begin(anchor = null)
        turn.beginPhase(LiveLatencyPhase.ANSWERING, 1_300)
        turn.mark("tts_first_pcm", 1_500)
        turn.mark("audio_presented", 1_600)
        turn.mark("answer_ready", 1_700)
        assertFalse(report().anchorKnown)
        assertNull(duration(LiveLatencyMetric.RECOGNITION))
        assertNull(duration(LiveLatencyMetric.ANSWER_READY))
        assertNull(duration(LiveLatencyMetric.OUTPUT_START))
        assertEquals(100L, duration(LiveLatencyMetric.OUTPUT_WAIT))
        assertTrue(report().outputObserved)
    }

    @Test fun futureAndNegativeBoundariesAreUnknown() {
        for (anchor in listOf(-1L, now + 1)) {
            begin(anchor = anchor)
            assertFalse(report().anchorKnown)
            assertNull(duration(LiveLatencyMetric.RECOGNITION))
        }
    }

    @Test fun noReadAloudEndsAfterAnswerWithoutInventingOutputTime() {
        val turn = begin(audio = false)
        turn.beginPhase(LiveLatencyPhase.ANSWERING, 1_300)
        turn.mark("answer_ready", 1_800)
        assertEquals(LiveLatencyStatus.NO_AUDIO, report().status)
        assertEquals(800L, duration(LiveLatencyMetric.ANSWER_READY))
        assertFalse(report().outputObserved)
        assertNull(duration(LiveLatencyMetric.OUTPUT_START))
    }

    @Test fun emptyOrUnavailableSpeechCanFinishWithoutAnAudioCallback() {
        val turn = begin()
        turn.mark("answer_ready", 1_700)
        turn.mark("no_audio", 1_800)
        assertEquals(LiveLatencyStatus.NO_AUDIO, report().status)
    }

    @Test fun actionTimingDoesNotMasqueradeAsModelGeneration() {
        val turn = begin(audio = false)
        turn.beginPhase(LiveLatencyPhase.ACTION, 1_250)
        turn.mark("answer_ready", 1_600)
        assertEquals(350L, duration(LiveLatencyMetric.ACTION))
        assertNull(duration(LiveLatencyMetric.ANSWER))
        assertEquals(0, report().answerAttempts)
    }

    @Test fun interruptedTurnFreezesAndCannotGainLateOutput() {
        val turn = begin()
        turn.beginPhase(LiveLatencyPhase.ANSWERING, 1_300)
        turn.mark("cancelled", 1_500)
        val stopped = report()
        turn.mark("audio_presented", 1_800)
        turn.mark("tts_finished", 2_000, status = "local_complete")
        assertEquals(stopped, report())
        assertEquals(LiveLatencyStatus.INTERRUPTED, report().status)
    }

    @Test fun replacedTurnIgnoresEveryOldCallback() {
        val old = begin()
        now = 2_100
        val current = begin(anchor = 2_000)
        val before = report()
        old.beginPhase(LiveLatencyPhase.SEARCHING, 2_200)
        old.mark("audio_presented", 2_300)
        old.mark("tts_finished", 2_400, status = "failed")
        assertEquals(before, report())
        current.mark("no_audio", 2_400)
        assertEquals(LiveLatencyStatus.NO_AUDIO, report().status)
    }

    @Test fun clearingForEndOrDisabledSettingRevokesTheTurn() {
        val old = begin()
        latency.clear()
        old.mark("audio_presented", 1_500)
        old.mark("answer_ready", 1_600)
        assertNull(latency.snapshot.value)
    }

    @Test fun firstOutputAndUnderrunMaximumAreStableAcrossRepeatedCallbacks() {
        val turn = begin()
        turn.mark("audio_presented", 1_500)
        turn.mark("audio_presented", 1_800)
        turn.mark("audio_track_drained", 1_900, underruns = 3)
        turn.mark("audio_track_drained", 1_950, underruns = 1)
        assertEquals(500L, duration(LiveLatencyMetric.OUTPUT_START))
        assertEquals(3, report().underruns)
    }

    @Test fun failureIsNotOverwrittenByEngineCompletion() {
        val turn = begin()
        turn.mark("inference_failed", 1_500)
        turn.mark("tts_finished", 1_600, status = "no_speech")
        assertEquals(LiveLatencyStatus.FAILED, report().status)
    }

    @Test fun speechStatusesDistinguishCancellationFailureAndSilentCompletion() {
        for ((status, expected) in mapOf("cancelled" to LiveLatencyStatus.INTERRUPTED,
            "closed" to LiveLatencyStatus.INTERRUPTED, "local_interrupted" to LiveLatencyStatus.FAILED,
            "failed" to LiveLatencyStatus.FAILED, "voice_unavailable" to LiveLatencyStatus.FAILED,
            "no_speech" to LiveLatencyStatus.NO_AUDIO, "fallback_complete" to LiveLatencyStatus.COMPLETED)) {
            val turn = begin()
            turn.mark("tts_finished", 1_500, status = status)
            assertEquals(status, expected, report().status)
        }
    }

    @Test fun noSpeechCompletionStillCompletesWhenOutputWasObserved() {
        val turn = begin()
        turn.mark("audio_presented", 1_500)
        turn.mark("tts_finished", 1_600, status = "no_speech")
        assertEquals(LiveLatencyStatus.COMPLETED, report().status)
    }

    @Test fun backwardPhasesAndPreBoundaryEventsCannotProduceNegativeTimes() {
        val turn = begin()
        turn.mark("audio_presented", 999)
        turn.beginPhase(LiveLatencyPhase.ANSWERING, 1_500)
        turn.beginPhase(LiveLatencyPhase.SEARCHING, 1_400)
        turn.mark("inference_finished", 1_450)
        turn.mark("answer_first_token", 1_450)
        turn.mark("answer_first_token", 1_550)
        assertEquals(LiveLatencyPhase.ANSWERING, report().phase)
        assertEquals(0, report().searchAttempts)
        assertEquals(50L, duration(LiveLatencyMetric.FIRST_TOKEN))
        assertFalse(report().outputObserved)
        assertTrue(report().durationsMs.values.all { it >= 0 })
    }

    @Test fun concurrentPcmAndGenerationCallbacksPreserveBothMeasurements() {
        val turn = begin()
        turn.beginPhase(LiveLatencyPhase.ANSWERING, 1_300)
        val executor = Executors.newFixedThreadPool(3)
        try {
            val jobs = listOf(
                executor.submit { turn.mark("tts_first_pcm", 1_600); turn.mark("tts_synthesis_start", 1_400) },
                executor.submit { turn.mark("audio_presented", 1_800) },
                executor.submit { turn.mark("answer_first_token", 1_500) },
            )
            jobs.forEach { it.get(3, TimeUnit.SECONDS) }
            assertEquals(200L, duration(LiveLatencyMetric.VOICE_SYNTHESIS))
            assertEquals(200L, duration(LiveLatencyMetric.OUTPUT_WAIT))
            assertEquals(200L, duration(LiveLatencyMetric.FIRST_TOKEN))
        } finally { executor.shutdownNow() }
    }

    @Test fun distinguishesVoiceQueueAndFirstMutexWaitAndCountsRequestedPaths() {
        val turn = begin()
        assertNull(report().voiceRequests)
        turn.mark("tts_queued", 1_300)
        turn.mark("tts_prepare_start", 1_450)
        turn.mark("tts_prepare_end", 1_500)
        turn.mark("tts_synthesis_start", 1_500)
        turn.mark("supertonic_mutex_wait_start", 1_510)
        turn.mark("supertonic_mutex_wait_end", 1_600)
        turn.voiceRequest(npu = true, at = 1_600)
        turn.mark("tts_first_pcm", 1_800)
        turn.mark("supertonic_mutex_wait_start", 1_900)
        turn.mark("supertonic_mutex_wait_end", 1_950)
        turn.voiceRequest(npu = false, at = 1_950)
        turn.voiceRequest(npu = true, at = 2_100)
        assertEquals(150L, duration(LiveLatencyMetric.VOICE_QUEUE))
        assertEquals(90L, duration(LiveLatencyMetric.VOICE_EXECUTION_WAIT))
        assertEquals(300L, duration(LiveLatencyMetric.VOICE_SYNTHESIS))
        assertEquals(LiveVoiceRequests(npu = 2, cpu = 1), report().voiceRequests)
    }

    @Test fun stoppedReplacedAndClearedTurnsCannotChangeVoicePathCounts() {
        val stopped = begin()
        stopped.voiceRequest(true, 1_300)
        stopped.mark("cancelled", 1_400)
        val frozen = report()
        stopped.voiceRequest(false, 1_500)
        assertEquals(frozen, report())
        now = 2_000
        val active = begin(anchor = 1_900)
        stopped.voiceRequest(true, 2_100)
        assertNull(report().voiceRequests)
        active.voiceRequest(false, 2_100)
        assertEquals(LiveVoiceRequests(0, 1), report().voiceRequests)
        latency.clear()
        active.voiceRequest(true, 2_200)
        assertNull(latency.snapshot.value)
    }
}
