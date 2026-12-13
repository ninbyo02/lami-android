package io.github.ninbyo02.lami.ui.screens.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveConversationBackchannelControllerTest {
    @Test fun continuousSpeechAndAPauseThatIsImmediatelyResumedNeverTriggerPlayback() = runTest {
        val reactions = mutableListOf<LiveConversationBackchannelPolicy.Reaction>()
        var played = 0
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = { floatArrayOf(0.1f) }, play = { played++ }, onReaction = reactions::add)
        controller.speechAllowed = true
        controller.beginUtterance()
        runCurrent()
        controller.onSpeechActivity(true)
        controller.onTranscript("今日は長めの相談をしたいと思っています。")
        advanceTimeBy(7_000)
        runCurrent()
        assertTrue(reactions.isEmpty())
        controller.onSpeechActivity(false)
        advanceTimeBy(200)
        controller.onSpeechActivity(true)
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(reactions.isEmpty())
        assertEquals(0, played)
        controller.close()
    }

    @Test fun newSpeechStopsPlayingCueAndAClosedSessionCannotPlayLater() = runTest {
        val reactions = mutableListOf<LiveConversationBackchannelPolicy.Reaction>()
        var playing = false
        var started = 0
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = { floatArrayOf(0.1f) }, play = {
                started++
                playing = true
                try { delay(1_000) } finally { playing = false }
            }, onReaction = reactions::add)
        controller.speechAllowed = true
        controller.beginUtterance()
        runCurrent()
        controller.onSpeechActivity(true)
        controller.onTranscript("今日は仕事の相談をしたいと思います")
        controller.onSpeechActivity(false)
        advanceTimeBy(320)
        runCurrent()
        assertTrue(playing)
        controller.onSpeechActivity(true)
        runCurrent()
        assertFalse(playing)
        assertEquals(1, started)
        controller.close()
        advanceTimeBy(10_000)
        controller.onTranscript("終了した後に届いた認識結果を無視します")
        controller.onSpeechActivity(false)
        runCurrent()
        assertEquals(1, reactions.size)
        assertEquals(1, started)
    }

    @Test fun unavailableEchoProtectionStillNodsWithoutSpeakingOrReplayingWhenEnabled() = runTest {
        val reactions = mutableListOf<LiveConversationBackchannelPolicy.Reaction>()
        var played = 0
        var prepared = 0
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = { prepared++; floatArrayOf(0.1f) }, play = { played++ }, onReaction = reactions::add)
        controller.beginUtterance()
        runCurrent()
        controller.onSpeechActivity(true)
        controller.onTranscript("今日は久しぶりに旅行の相談をします")
        controller.onSpeechActivity(false)
        advanceTimeBy(320)
        runCurrent()
        assertEquals(listOf(LiveConversationBackchannelPolicy.Reaction(null)), reactions)
        assertEquals(0, prepared)
        controller.speechAllowed = true
        controller.onTranscript("今日は久しぶりに旅行の相談をします。")
        advanceTimeBy(8_000)
        runCurrent()
        assertEquals(0, played)
        controller.close()
    }

    @Test fun aRouteChangeStopsPlaybackAndDoesNotRestartTheSameCue() = runTest {
        var playing = false
        var started = 0
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = { floatArrayOf(0.1f) }, play = {
                started++
                playing = true
                try { delay(1_000) } finally { playing = false }
            }, onReaction = {})
        controller.speechAllowed = true
        controller.beginUtterance()
        runCurrent()
        controller.onSpeechActivity(true)
        controller.onTranscript("今日は仕事の相談があって悩んでいます")
        controller.onSpeechActivity(false)
        advanceTimeBy(320)
        runCurrent()
        assertTrue(playing)
        controller.speechAllowed = false
        runCurrent()
        assertFalse(playing)
        controller.speechAllowed = true
        controller.onTranscript("今日は仕事の相談があって悩んでいます。")
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, started)
        controller.close()
    }

    @Test fun aRestartCannotOpenAnotherVoiceSessionWhileCancelledPreparationIsClosing() = runTest {
        var opened = 0
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = {
                opened++
                try { delay(10_000); null } finally { withContext(NonCancellable) { delay(500) } }
            }, play = {}, onReaction = {})
        controller.speechAllowed = true
        controller.beginUtterance()
        runCurrent()
        controller.finishUtterance()
        controller.beginUtterance()
        runCurrent()
        assertEquals(1, opened)
        advanceTimeBy(501)
        runCurrent()
        controller.beginUtterance()
        runCurrent()
        assertEquals(2, opened)
        controller.finishAndJoin()
    }

    @Test fun slowPreparationNeverDelaysANodOrCausesLateSpeech() = runTest {
        val prepared = CompletableDeferred<Unit>()
        val reactions = mutableListOf<LiveConversationBackchannelPolicy.Reaction>()
        var played = 0
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = { prepared.await(); floatArrayOf(0.1f) }, play = { played++ }, onReaction = reactions::add)
        controller.speechAllowed = true
        controller.beginUtterance()
        runCurrent()
        controller.onSpeechActivity(true)
        controller.onTranscript("今日は仕事の相談があって悩んでいます")
        controller.onSpeechActivity(false)
        advanceTimeBy(320)
        runCurrent()
        assertEquals(listOf(LiveConversationBackchannelPolicy.Reaction(null)), reactions)
        prepared.complete(Unit)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(0, played)
        controller.finishAndJoin()
    }

    @Test fun finalAnswerPreemptsPendingBoundaryAndWaitsForPreparationCleanup() = runTest {
        var preparationClosed = false
        var reactions = 0
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = { try { delay(10_000); null } finally { preparationClosed = true } },
            play = { error("An answer must preempt this cue") }, onReaction = { reactions++ })
        controller.speechAllowed = true
        controller.beginUtterance()
        runCurrent()
        controller.onSpeechActivity(true)
        controller.onTranscript("今日は仕事の相談があって悩んでいます")
        controller.onSpeechActivity(false)
        advanceTimeBy(100)
        controller.finishAndJoin()
        assertTrue(preparationClosed)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(0, reactions)
    }

    @Test fun latePartialAndVoiceFailureDoNotReactToOldSilence() = runTest {
        var reactions = 0
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = { error("voice unavailable") }, play = { error("no cached cue") }, onReaction = { reactions++ })
        controller.speechAllowed = true
        controller.beginUtterance()
        runCurrent()
        controller.onSpeechActivity(true)
        controller.onSpeechActivity(false)
        advanceTimeBy(1_000)
        runCurrent()
        controller.onTranscript("これは無音になってから遅れて届いた認識結果です")
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(0, reactions)
        controller.close()
    }

    @Test fun preparationFollowsTheCurrentTopicWithoutOpeningParallelVoiceSessions() = runTest {
        val first = CompletableDeferred<Unit>()
        val prepared = mutableListOf<String>()
        var concurrent = 0
        var maximum = 0
        val reactions = mutableListOf<LiveConversationBackchannelPolicy.Reaction>()
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = { phrase ->
                concurrent++; maximum = maxOf(maximum, concurrent)
                try {
                    prepared += phrase
                    if (phrase == "うん。") first.await()
                    floatArrayOf(0.1f)
                } finally { concurrent-- }
            }, play = {}, onReaction = reactions::add)
        controller.speechAllowed = true
        controller.beginUtterance(); runCurrent()
        controller.onSpeechActivity(true)
        controller.onTranscript("今日の試験に合格しました")
        first.complete(Unit); runCurrent()
        assertEquals(listOf("うん。", "よかった。", "いいね。", "そうなんだ。"), prepared)
        controller.onSpeechActivity(false)
        advanceTimeBy(320); runCurrent()
        assertEquals("よかった。", reactions.single().phrase)
        assertEquals(1, maximum)
        controller.close()
    }

    @Test fun aRevisionCancelsAnInappropriateCueWithoutSpeakingAnotherOneAtTheOldBoundary() = runTest {
        var started = 0
        var playing = false
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = { floatArrayOf(0.1f) }, play = {
                started++; playing = true
                try { delay(1_000) } finally { playing = false }
            }, onReaction = {})
        controller.speechAllowed = true
        controller.beginUtterance(); runCurrent()
        controller.onSpeechActivity(true); controller.onTranscript("今日の試験に合格しました"); runCurrent()
        controller.onSpeechActivity(false); advanceTimeBy(320); runCurrent()
        assertTrue(playing)
        controller.onTranscript("今日の試験に合格しました。"); runCurrent()
        assertTrue(playing)
        controller.onTranscript("今日の試験には合格しなかったのでつらいです"); runCurrent()
        assertFalse(playing)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, started)
        controller.close()
    }

    @Test fun failedPreparationIsNotRetriedOnEveryPartialAndNeverSynthesizesUnrelatedReactions() = runTest {
        val prepared = mutableListOf<String>()
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = { prepared += it; null }, play = { error("No prepared voice") }, onReaction = {})
        controller.speechAllowed = true
        controller.beginUtterance(); runCurrent()
        repeat(20) { controller.onTranscript("昨日の仕事は本当につらかった"); runCurrent() }
        assertEquals(setOf("うん。", "そっか。", "大変だね。"), prepared.toSet())
        assertEquals(3, prepared.size)
        controller.close()
    }

    @Test fun enablingSpeechPreparesOnlyTheCurrentTopicAfterManySilentPartials() = runTest {
        val prepared = mutableListOf<String>()
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = { prepared += it; floatArrayOf(0.1f) }, play = {}, onReaction = {})
        controller.beginUtterance()
        repeat(30) { controller.onTranscript("昨日の仕事は本当につらかった"); runCurrent() }
        controller.onTranscript("今日の試験に合格しました")
        runCurrent()
        assertTrue(prepared.isEmpty())
        controller.speechAllowed = true
        runCurrent()
        assertEquals(listOf("よかった。", "いいね。", "うん。", "そうなんだ。"), prepared)
        controller.close()
    }

    @Test fun losingEchoProtectionCancelsPreparationWithoutOpeningAnotherClip() = runTest {
        var opened = 0
        var closed = false
        var played = 0
        val controller = LiveConversationBackchannelController(backgroundScope, { testScheduler.currentTime },
            prepare = {
                opened++
                try { delay(10_000); floatArrayOf(0.1f) } finally { closed = true }
            }, play = { played++ }, onReaction = {})
        controller.speechAllowed = true
        controller.beginUtterance(); runCurrent()
        controller.speechAllowed = false
        runCurrent()
        controller.onTranscript("今日の試験に合格しました")
        advanceTimeBy(20_000); runCurrent()
        assertTrue(closed)
        assertEquals(1, opened)
        assertEquals(0, played)
        controller.finishAndJoin()
    }
}
