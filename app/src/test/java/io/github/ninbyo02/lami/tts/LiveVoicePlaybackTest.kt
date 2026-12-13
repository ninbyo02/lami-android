package io.github.ninbyo02.lami.tts

import org.junit.Assert.*
import org.junit.Test

class LiveVoicePlaybackTest {
    @Test fun onlyPresentedVoiceOpensTheMouthAndSilenceClosesIt() {
        val timeline = LivePcmMouthTimeline()
        // Writes can accept a slice of a larger array; leading data outside the slice is irrelevant.
        val samples = FloatArray(480) { 0.9f } + FloatArray(480) + FloatArray(480) { 0.02f } +
            FloatArray(480) { 0.3f } + FloatArray(2_400) + FloatArray(480) { 0.3f }
        timeline.queue(samples, 480, samples.size - 480)

        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(0, 100))
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(480, 120))
        assertEquals(LiveVoiceMouth.SMALL, timeline.presented(481, 121))
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(961, 141))
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(1_680, 170))
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(2_880, 220))
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(3_841, 260))
    }

    @Test fun aStoppedPlayheadClosesTheMouthUntilOutputAdvancesAgain() {
        val timeline = LivePcmMouthTimeline()
        timeline.queue(FloatArray(2_400) { 0.3f }, 0, 2_400)
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(20, 100))
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(20, 179))
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(20, 180))
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(0, 200))
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(21, 201))
    }

    @Test fun sentencePauseClosesAtThePlayedBoundaryAndReopensOnTheNextVoice() {
        val pauses = LivePcmSentencePauses()
        val timeline = LivePcmMouthTimeline(sentencePauses = pauses)
        val speech = FloatArray(480) { 0.3f }
        val clause = speech + FloatArray(480)
        val sentenceEnd = speech + FloatArray(100)
        val nextStart = FloatArray(140) + speech
        pauses.queue(clause)
        pauses.queue(sentenceEnd)
        pauses.endSentence()
        pauses.queue(nextStart)
        // The startup buffer may merge the two sides of a boundary into a single write.
        val combined = clause + sentenceEnd + nextStart
        timeline.queue(combined, 0, 1_200)
        timeline.queue(combined, 1_200, combined.size - 1_200)

        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(0, 100))
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(960, 140)) // A short clause pause keeps the existing hold.
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(1_440, 160))
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(1_441, 161))
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(1_680, 170))
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(1_681, 171))
    }

    @Test fun missingOrAlreadyPlayedSilenceDoesNotKeepTheMouthClosedOverSpeech() {
        val pauses = LivePcmSentencePauses()
        val timeline = LivePcmMouthTimeline(sentencePauses = pauses)
        val speech = FloatArray(480) { 0.3f }
        val shortPause = FloatArray(240)
        pauses.queue(speech)
        pauses.endSentence()
        pauses.queue(speech)
        pauses.endSentence()
        pauses.queue(shortPause)
        timeline.queue(speech + speech + shortPause, 0, 1_200)

        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(481, 120))
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(961, 140))
        pauses.queue(speech)
        timeline.queue(speech, 0, speech.size)
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(1_300, 154))
    }

    @Test fun interruptionUsesTheLastPlayedSentenceEvenWhenSynthesisIsAlreadyComplete() {
        val progress = LivePcmSentencePauses()
        val speech = FloatArray(480) { 0.3f }
        progress.queue(speech)
        progress.endSentence()
        progress.queue(FloatArray(240))
        progress.queue(speech) // The final sentence has no punctuation.
        progress.finishSpeech()

        assertNull(progress.interruptionPoint())
        progress.isPausedAt(200)
        assertEquals(0, progress.interruptionPoint())
        progress.isPausedAt(480)
        assertEquals(1, progress.interruptionPoint())
        progress.isPausedAt(800)
        assertEquals(1, progress.interruptionPoint())
        progress.isPausedAt(1_200)
        assertNull(progress.interruptionPoint())
    }

    @Test fun stoppingAResumedReadingKeepsItsAbsolutePosition() {
        val progress = LivePcmSentencePauses(resumeAfterSentence = 2)
        val speech = FloatArray(480) { 0.3f }
        assertEquals(2, progress.interruptionPoint())
        progress.queue(speech)
        progress.endSentence()
        progress.queue(speech)
        progress.endSentence()
        progress.finishSpeech()

        progress.isPausedAt(700)
        assertEquals(3, progress.interruptionPoint())
        progress.finishPlayback()
        assertNull(progress.interruptionPoint())
    }

    @Test fun anInterruptedCueCannotAnimateOrClearANewerReply() {
        val playback = LiveVoicePlayback()
        val cue = requireNotNull(playback.begin(LiveVoiceOutput.CUE))
        cue.present(LiveVoiceMouth.SMALL)
        assertEquals(LiveVoicePlaybackState(LiveVoiceOutput.CUE, LiveVoiceMouth.SMALL), playback.state.value)
        val reply = requireNotNull(playback.begin(LiveVoiceOutput.PCM_REPLY))
        reply.present(LiveVoiceMouth.CLOSED)
        assertEquals(LiveVoicePlaybackState(), playback.state.value)
        assertNull(playback.begin(LiveVoiceOutput.CUE))
        reply.present(LiveVoiceMouth.OPEN)
        cue.present(LiveVoiceMouth.SMALL)
        cue.close()
        assertEquals(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.OPEN), playback.state.value)
        reply.present(LiveVoiceMouth.CLOSED)
        assertEquals(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.CLOSED), playback.state.value)
        playback.clear()
        reply.present(LiveVoiceMouth.OPEN)
        reply.close()
        assertEquals(LiveVoicePlaybackState(), playback.state.value)
    }
}
