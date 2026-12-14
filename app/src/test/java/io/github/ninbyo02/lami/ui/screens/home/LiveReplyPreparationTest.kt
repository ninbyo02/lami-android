package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXReply
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.geniex.GenieXTurn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveReplyPreparationTest {
    private val route = GenieXRoute(GenieXModel("model.gguf", "/models/model.gguf", canRequestNpu = true), ComputeTarget.NPU)
    private val question = "京都の名物は何ですか"
    private val changedQuestion = "奈良の名物は何ですか"
    private val opening = "京都では八つ橋が有名です。"
    private val reply = GenieXReply(opening, null, ComputeTarget.NPU)

    private fun turns(question: String, note: String = "") = listOf(GenieXTurn("user", note + question))

    @Test fun waitsForAQuietStablePartialAndDeliversTheSameGenerationAfterRecognition() = runTest {
        val done = CompletableDeferred<Unit>()
        val delivered = mutableListOf<String>()
        var starts = 0
        var headStart: Long? = null
        val preparation = LiveReplyPreparation(backgroundScope) { text ->
            starts++
            PreparedLiveReply(backgroundScope, route, turns(text), { testScheduler.currentTime }) { emit ->
                emit(opening)
                done.await()
                reply
            }
        }

        preparation.onTranscript(question)
        advanceTimeBy(1_000)
        assertEquals(0, starts)
        preparation.onActivity(LiveSpeechActivity(speaking = false))
        advanceTimeBy(249)
        assertEquals(0, starts)
        advanceTimeBy(101)
        assertEquals(1, starts)
        assertTrue(delivered.isEmpty())

        val accepted = checkNotNull(preparation.take("$question？"))
        preparation.close()
        val answer = async {
            accepted.consume(route, turns("$question？"), { headStart = it }, delivered::add)
        }
        runCurrent()
        assertEquals(listOf(opening), delivered)
        assertEquals(100L, headStart)
        assertFalse(answer.isCompleted)
        done.complete(Unit)
        assertSame(reply, answer.await())
        assertEquals(1, starts)
    }

    @Test fun resumedSpeechRevokesTheOldRequestAndTheRevisedQuestionUsesTheNormalRoute() = runTest {
        var cancelled = false
        var starts = 0
        val preparation = LiveReplyPreparation(backgroundScope) { text ->
            starts++
            PreparedLiveReply(backgroundScope, route, turns(text), { testScheduler.currentTime }) {
                try { awaitCancellation() } finally { cancelled = true }
            }
        }
        preparation.onTranscript(question)
        preparation.onActivity(LiveSpeechActivity(speaking = false))
        advanceTimeBy(300)
        preparation.onActivity(LiveSpeechActivity(speaking = true))
        preparation.onTranscript(changedQuestion)
        preparation.onActivity(LiveSpeechActivity(speaking = false))
        advanceTimeBy(300)

        assertTrue(cancelled)
        assertEquals(1, starts)
        assertNull(preparation.take(changedQuestion))
        assertNull(preparation.take(question))
    }

    @Test fun aNewPartialRestartsTheStabilityWindowAndAFinalTextChangeCannotClaimIt() = runTest {
        val started = mutableListOf<String>()
        val preparation = LiveReplyPreparation(backgroundScope) { text ->
            started.add(text)
            PreparedLiveReply(backgroundScope, route, turns(text), { testScheduler.currentTime }) { reply }
        }
        preparation.onActivity(LiveSpeechActivity(speaking = false))
        preparation.onTranscript(question)
        advanceTimeBy(200)
        preparation.onTranscript(changedQuestion)
        advanceTimeBy(200)
        assertTrue(started.isEmpty())
        advanceTimeBy(60)
        assertEquals(listOf(changedQuestion), started)
        assertNull(preparation.take(question))
        preparation.close()
    }

    @Test fun changedMemoryAndFailedPreparationFallBackWithoutPublishingSpeculativeTokens() = runTest {
        val emitted = mutableListOf<String>()
        val prepared = PreparedLiveReply(backgroundScope, route, turns(question, "以前の話。"), { 0L }) {
            it(opening)
            reply
        }
        assertNull(prepared.consume(route, turns(question, "別の話。"), {}, emitted::add))
        val failed = PreparedLiveReply(backgroundScope, route, turns(question), { 0L }) {
            it(opening)
            error("model request failed")
        }
        assertNull(failed.consume(route, turns(question), {}, emitted::add))
        assertTrue(emitted.isEmpty())
    }

    @Test fun anUnclaimedReplyExpiresAndToolRequestsAreIneligible() = runTest {
        var cancelled = false
        val prepared = PreparedLiveReply(backgroundScope, route, turns(question), { testScheduler.currentTime }) {
            try { awaitCancellation() } finally { cancelled = true }
        }
        advanceTimeBy(2_001)
        assertTrue(cancelled)
        assertNull(prepared.consume(route, turns(question), {}, { error("unexpected token") }))
        assertEquals(question, liveReplyPreparationQuestion("$question？"))
        for (text in listOf("エアコンをつけられますか", "ネットで調べられますか", "カレンダーに予定を追加できますか", "京都に行くんだけど", "うん")) {
            assertNull(text, liveReplyPreparationQuestion(text))
        }
        assertNull(liveReplyPreparationQuestion("旅行の件、どこまで決まりましたか？"))
    }
}
