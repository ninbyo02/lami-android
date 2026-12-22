package io.github.ninbyo02.lami.tts

import org.junit.Assert.*
import org.junit.Test

class LiveVoicePlaybackTest {
    @Test fun nativeRateOutputKeepsSentenceMarkersAlignedWithCanonicalPcm() {
        val pauses = LivePcmSentencePauses()
        val timeline = LivePcmMouthTimeline(sampleRate = 48_000, sentencePauses = pauses)
        val first = FloatArray(480) { 0.3f } + FloatArray(240)
        val next = FloatArray(120) + FloatArray(480) { 0.3f }
        pauses.queue(first)
        pauses.endSentence()
        pauses.queue(next)
        val canonical = first + next
        val native = FloatArray(canonical.size * 2) { canonical[it / 2] }
        timeline.queue(native, 0, native.size)

        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(960, 100))
        assertFalse(timeline.isSentencePause)
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(962, 101))
        assertTrue(timeline.isSentencePause)
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(1_680, 115))
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(1_682, 116))
        assertFalse(timeline.isSentencePause)
    }

    @Test fun onlyDirectReplyOpeningsChooseAnExpression() {
        assertEquals(LiveReplyExpression.BRIGHT, liveReplyExpressionCue("それは、よかったですね。")?.expression)
        assertEquals(LiveReplyExpression.BRIGHT, liveReplyExpressionCue("おめでとうございます！")?.expression)
        assertEquals(LiveReplyExpression.GENTLE, liveReplyExpressionCue("どうか無理はしないでくださいね。")?.expression)
        assertEquals(LiveReplyExpression.GENTLE, liveReplyExpressionCue("大変でしたね。")?.expression)
        assertNull(liveReplyExpressionCue("「よかったですね」と言いました。"))
        assertNull(liveReplyExpressionCue("よかったですね？"))
        assertNull(liveReplyExpressionCue("よかったかどうかは分かりません。"))
        assertNull(liveReplyExpressionCue("操作を受け付けました。"))
    }

    @Test fun preparedExpressionsChangeAtThePlayedVoiceFramesAndClearForAnOrdinarySentence() {
        val pauses = LivePcmSentencePauses()
        val timeline = LivePcmMouthTimeline(sentencePauses = pauses)
        val speech = FloatArray(480) { 0.25f }
        val first = FloatArray(90) + speech + FloatArray(240)
        val second = FloatArray(120) + speech + FloatArray(240)
        val third = FloatArray(160) + speech
        pauses.prepareSentenceOpening("よかったですね。")
        pauses.queue(first)
        pauses.endSentence()
        pauses.prepareSentenceOpening("無理しないでくださいね。")
        pauses.queue(second)
        pauses.endSentence()
        pauses.prepareSentenceOpening("今日は休んでください。")
        pauses.queue(third)
        val merged = first + second + third
        timeline.queue(merged, 0, merged.size)

        timeline.presented(90, now = 10)
        assertNull(timeline.replyExpression)
        timeline.presented(91, now = 11)
        val bright = timeline.replyExpression
        assertEquals(LiveReplyExpression.BRIGHT, bright?.expression)
        timeline.presented(first.size.toLong() + 120, now = 40)
        assertTrue(timeline.isSentencePause)
        assertSame(bright, timeline.replyExpression)
        timeline.presented(first.size.toLong() + 121, now = 41)
        assertEquals(LiveReplyExpression.GENTLE, timeline.replyExpression?.expression)
        timeline.presented(first.size.toLong() + second.size + 161, now = 80)
        assertNull(timeline.replyExpression)
    }

    @Test fun staleReplyAndCueTracksCannotSetTheCurrentExpression() {
        val playback = LiveVoicePlayback()
        val warm = requireNotNull(liveReplyExpressionCue("無理しないでくださいね。"))
        val old = requireNotNull(playback.begin(LiveVoiceOutput.PCM_REPLY))
        old.present(LiveVoiceMouth.SMALL, false, warm)
        assertSame(warm, playback.state.value.replyExpression)
        playback.clear()
        val cue = requireNotNull(playback.begin(LiveVoiceOutput.CUE))
        old.present(LiveVoiceMouth.SMALL, false, warm)
        cue.present(LiveVoiceMouth.OPEN, false, warm)
        assertNull(playback.state.value.replyExpression)
        assertEquals(LiveVoiceOutput.CUE, playback.state.value.output)
    }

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
        assertFalse(timeline.isSentencePause)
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
        assertFalse(timeline.isSentencePause)
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(1_440, 160))
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(1_441, 161))
        assertTrue(timeline.isSentencePause)
        assertEquals(LiveVoiceMouth.CLOSED, timeline.presented(1_680, 170))
        assertEquals(LiveVoiceMouth.OPEN, timeline.presented(1_681, 171))
        assertFalse(timeline.isSentencePause)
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
        reply.present(LiveVoiceMouth.CLOSED, isSentencePause = true)
        assertEquals(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.CLOSED, isSentencePause = true), playback.state.value)
        reply.present(LiveVoiceMouth.SMALL)
        assertFalse(playback.state.value.isSentencePause)
        playback.clear()
        reply.present(LiveVoiceMouth.OPEN)
        reply.close()
        assertEquals(LiveVoicePlaybackState(), playback.state.value)
    }
}
