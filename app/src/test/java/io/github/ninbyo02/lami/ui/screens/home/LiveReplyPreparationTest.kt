package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXReply
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.tts.CommittedLiveOpeningPcm
import io.github.ninbyo02.lami.tts.LiveOpeningPcmPreparation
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

    @Test fun acceptedReadyOpeningSurvivesReplyCleanupAndCanOnlyBePlayedOnce() = runTest {
        val voice = Any()
        val source = Any()
        val stages = mutableListOf<String>()
        val candidate = LiveOpeningPcmPreparation(voice, 1L, { testScheduler.currentTime }, stages::add)
        candidate.append(floatArrayOf(0.25f, -0.5f))
        assertTrue(candidate.complete(source, opening, "settings"))
        var preparations = 0
        val prepared = PreparedLiveReply(backgroundScope, route, turns(question), { testScheduler.currentTime },
            prepareOpening = { text ->
                assertEquals(opening, text)
                preparations++
                candidate
            }) { emit -> emit(opening); reply }
        assertEquals(1, preparations)
        assertNull(prepared.takePreparedOpening { error("unaccepted audio must remain private") })
        val delivered = mutableListOf<String>()
        var committed: CommittedLiveOpeningPcm? = null
        val answer = prepared.consume(route, turns("$question？"), onReuse = {
            committed = prepared.takePreparedOpening { it.commit(voice) }
            assertNull(prepared.takePreparedOpening { error("candidate already detached") })
        }, onToken = delivered::add)
        assertSame(reply, answer)
        assertEquals(listOf(opening), delivered)
        assertNull(prepared.takePreparedOpening { error("reply already closed") })
        val pcm = checkNotNull(committed)
        val played = mutableListOf<Float>()
        assertTrue(pcm.replay(source, opening, "settings") { played.addAll(it.toList()) })
        assertFalse(pcm.replay(source, opening, "settings") { error("opening replayed twice") })
        pcm.close()
        assertEquals(listOf(0.25f, -0.5f), played)
        assertFalse(stages.contains("tts_pcm_preparation_discarded"))
    }

    @Test fun incompleteOpeningIsDiscardedWithoutDelayingTheAcceptedText() = runTest {
        val voice = Any()
        val stages = mutableListOf<String>()
        var cancellations = 0
        val candidate = LiveOpeningPcmPreparation(voice, 2L, { testScheduler.currentTime }, stages::add)
        candidate.attachCancellation { cancellations++ }
        candidate.append(floatArrayOf(0.25f))
        val prepared = PreparedLiveReply(backgroundScope, route, turns(question), { testScheduler.currentTime },
            prepareOpening = { candidate }) { emit -> emit(opening); reply }
        val delivered = mutableListOf<String>()
        var commits = 0
        val answer = prepared.consume(route, turns(question), onReuse = {
            commits++
            assertNull(prepared.takePreparedOpening { it.commit(voice) })
        }, onToken = delivered::add)
        assertSame(reply, answer)
        assertEquals(listOf(opening), delivered)
        assertEquals(1, commits)
        assertEquals(1, cancellations)
        assertEquals(1, stages.count { it == "tts_pcm_preparation_discarded" })
        assertFalse(candidate.complete(Any(), opening, "settings"))
        assertNull(candidate.commit(voice))
    }

    @Test fun changedModelInputDiscardsReadyAudioAndDoesNotPublishRequestIds() = runTest {
        val voice = Any()
        val stages = mutableListOf<String>()
        var cancellations = 0
        val candidate = LiveOpeningPcmPreparation(voice, 3L, { testScheduler.currentTime }, stages::add)
        candidate.attachCancellation { cancellations++ }
        candidate.append(floatArrayOf(0.25f))
        assertTrue(candidate.complete(Any(), opening, "settings"))
        val ids = PreparedLiveRequestIds()
        val published = mutableListOf<Long>()
        val prepared = PreparedLiveReply(backgroundScope, route, turns(question), { testScheduler.currentTime },
            prepareOpening = { candidate }, requestIds = ids) { emit ->
            ids.record(31L)
            emit(opening)
            reply
        }
        assertNull(prepared.consume(route, turns(question, "changed memory"),
            onReuse = { error("different input was accepted") },
            onToken = { error("different input published text") }, onRequestSubmitted = published::add))
        assertTrue(published.isEmpty())
        assertEquals(1, cancellations)
        assertEquals(1, stages.count { it == "tts_pcm_preparation_discarded" })
        assertNull(candidate.commit(voice))
    }

    @Test fun cancellingAcceptedConsumptionClosesTheUnclaimedAudioAndProducer() = runTest {
        val voice = Any()
        var synthesisCancelled = false
        var generationCancelled = false
        val candidate = LiveOpeningPcmPreparation(voice, 4L, { testScheduler.currentTime })
        candidate.attachCancellation { synthesisCancelled = true }
        candidate.append(floatArrayOf(0.25f))
        val prepared = PreparedLiveReply(backgroundScope, route, turns(question), { testScheduler.currentTime },
            prepareOpening = { candidate }) { emit ->
            emit(opening)
            try { awaitCancellation() } finally { generationCancelled = true }
        }
        val delivered = mutableListOf<String>()
        val answer = async { prepared.consume(route, turns(question), {}, delivered::add) }
        runCurrent()
        assertEquals(listOf(opening), delivered)
        assertFalse(synthesisCancelled)
        answer.cancel()
        runCurrent()
        assertTrue(answer.isCancelled)
        assertTrue(synthesisCancelled)
        assertTrue(generationCancelled)
        assertNull(candidate.commit(voice))
        assertNull(prepared.takePreparedOpening { error("cancelled turn retained audio") })
    }

    @Test fun aReplyClaimedBeforeItsFirstSentenceDoesNotStartLateSpeculativeAudio() = runTest {
        val firstToken = CompletableDeferred<Unit>()
        val prepared = PreparedLiveReply(backgroundScope, route, turns(question), { testScheduler.currentTime },
            prepareOpening = { error("accepted generation should use ordinary synthesis") }) { emit ->
            firstToken.await()
            emit(opening)
            reply
        }
        val delivered = mutableListOf<String>()
        val answer = async { prepared.consume(route, turns(question), {}, delivered::add) }
        runCurrent()
        assertFalse(answer.isCompleted)
        firstToken.complete(Unit)
        assertSame(reply, answer.await())
        assertEquals(listOf(opening), delivered)
    }

    @Test fun acceptedRequestIdsArePublishedBeforeTokensIncludingRetriesAndStopAfterClose() = runTest {
        val ids = PreparedLiveRequestIds()
        val retry = CompletableDeferred<Unit>()
        val published = mutableListOf<Long>()
        val delivered = mutableListOf<String>()
        val prepared = PreparedLiveReply(backgroundScope, route, turns(question), { testScheduler.currentTime },
            requestIds = ids) { emit ->
            ids.record(41L)
            emit(opening)
            retry.await()
            ids.record(42L)
            emit("次の文。")
            reply
        }
        assertTrue(published.isEmpty())
        val answer = async {
            prepared.consume(route, turns(question), onReuse = { assertEquals(listOf(41L), published) }, onToken = {
                assertEquals(if (delivered.isEmpty()) listOf(41L) else listOf(41L, 42L), published)
                delivered += it
            }, onRequestSubmitted = published::add)
        }
        runCurrent()
        assertEquals(listOf(41L), published)
        retry.complete(Unit)
        assertSame(reply, answer.await())
        assertEquals(listOf(opening, "次の文。"), delivered)
        ids.record(43L)
        ids.publishTo { error("closed request IDs were published again") }
        assertEquals(listOf(41L, 42L), published)
    }

    @Test fun speculativeRequestIdsAreBoundedAndPublishedOnlyOnce() {
        val ids = PreparedLiveRequestIds()
        ids.record(-1L)
        for (id in 1L..10L) ids.record(id)
        ids.record(3L)
        val published = mutableListOf<Long>()
        ids.publishTo(published::add)
        ids.publishTo { error("request IDs were attached to a second turn") }
        ids.record(11L)
        assertEquals((1L..8L).toList(), published)
        ids.close()
    }
}
