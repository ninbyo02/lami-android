package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.web.*
import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class LiveSearchRefinementTest {
    private val owner = WebSearchOwner(45, "この写真に似た照明をネットで探して", "live:1:model-a")
    private val observation = """{"category":"シーリングライト","features":["丸型","白色"],"visible_text":[]}"""
    private fun web(scope: CoroutineScope) = WebSearchConversation(scope, WebSearchPageReader { hit, _ ->
        WebSearchSource(hit, "検索語に対応する候補資料", WebSearchBodyStatus.READ)
    }, ::testWebSearchSkill)
    private fun complete(web: WebSearchConversation, product: String = "候補A") {
        val pending = web.pending!!
        web.obtained(pending.id, WebSearchSnapshot(pending.request.query, listOf(
            WebSearchHit(product, "https://example.org/$product", product),
        )))
        web.searchViewReleased(pending.id)
    }
    private fun update(state: LiveVisualSearch, text: String): Boolean {
        val token = state.beginContinuation() ?: return false
        return try { token.accept(text) } finally { token.close() }
    }

    @Test fun conditionsAddedDuringObservationUseTheOriginalImageAndLatestBudget() = runTest {
        val web = web(this)
        val state = LiveVisualSearch(web)
        val image = CompletableDeferred<String>()
        var descriptions = 0
        val result = async { state.lookup(owner, owner.draft, { true }) { descriptions++; image.await() } }
        runCurrent()
        assertTrue(update(state, "予算は1万円まで"))
        assertTrue(update(state, "日本製を優先"))
        assertTrue(update(state, "予算は2万円にして"))
        assertNull(web.pending)
        image.complete(observation)
        runCurrent()
        val query = web.pending!!.request.query
        assertTrue(query.contains("シーリングライト"))
        assertTrue(query.contains("2万円以下"))
        assertTrue(query.contains("日本製"))
        assertFalse(query.contains("1万円"))
        complete(web)
        advanceUntilIdle()
        assertEquals(1, descriptions)
        assertTrue(result.await().prompt.contains("最新の検索条件：2万円以下・日本製"))
        state.finish(owner)
    }

    @Test fun anUpdateCancelsOnlyRetrievalAndLateBrowserResultsCannotOverwriteTheLatestQuery() = runTest {
        val web = web(this)
        val state = LiveVisualSearch(web)
        val result = async { state.lookup(owner, owner.draft, { true }) { observation } }
        runCurrent()
        val old = web.pending!!
        assertTrue(update(state, "予算は1万円まで、日本製を優先"))
        runCurrent()
        val latest = web.pending!!
        assertNotEquals(old.id, latest.id)
        assertFalse(result.isCancelled)
        web.obtained(old.id, WebSearchSnapshot(old.request.query, listOf(WebSearchHit("古い候補", "https://example.org/old", "old"))))
        web.searchViewReleased(old.id)
        assertEquals(latest.id, web.pending!!.id)
        complete(web, "最新候補")
        advanceUntilIdle()
        assertEquals("最新候補", result.await().evidence.sources.single().hit.title)
        state.finish(owner)
    }

    @Test fun changesDuringAnsweringDiscardTheOldAnswerAndSerializeTheNextInference() = runTest {
        val web = web(this)
        val state = LiveVisualSearch(web)
        val oldAnswer = CompletableDeferred<String>()
        var descriptions = 0
        var generations = 0
        var oldIsCurrent: (() -> Boolean)? = null
        val result = async {
            state.answer(owner, owner.draft, { true }, { descriptions++; observation }) { lookup, current ->
                generations++
                if (generations == 1) { oldIsCurrent = current; oldAnswer.await() }
                else {
                    assertTrue(lookup.question.contains("2万円以下"))
                    assertTrue(current())
                    "2万円以下の最新候補"
                }
            }
        }
        runCurrent(); complete(web, "古い候補"); runCurrent()
        assertEquals(LiveVisualSearchStage.ANSWERING, state.stage)
        assertTrue(oldIsCurrent!!())
        assertTrue(update(state, "予算は2万円にして"))
        assertFalse(oldIsCurrent!!())
        assertTrue(state.sources.isEmpty())
        assertEquals(1, generations)
        assertNull(web.pending) // No overlapping native inference or retrieval of the old answer.
        oldAnswer.complete("古い回答")
        runCurrent()
        assertEquals(1, generations)
        assertTrue(web.pending!!.request.query.contains("2万円以下"))
        complete(web, "最新候補")
        advanceUntilIdle()
        assertEquals("2万円以下の最新候補", result.await().value)
        assertEquals(1, descriptions)
        assertEquals(2, generations)
        assertEquals("最新候補", state.sources.single().hit.title)
        assertFalse(state.acceptsConditions)
        state.finish(owner)
    }

    @Test fun anUtteranceBeginningBeforeAnswerCompletionCanStillRefineTheSearch() = runTest {
        val web = web(this)
        val state = LiveVisualSearch(web)
        var generations = 0
        val result = async {
            state.answer(owner, owner.draft, { true }, { observation }) { _, _ -> ++generations }
        }
        runCurrent()
        val speaking = state.beginContinuation()!!
        complete(web)
        runCurrent()
        assertEquals(1, generations)
        assertFalse(result.isCompleted)
        assertTrue(speaking.accept("日本製を優先"))
        speaking.close()
        runCurrent()
        complete(web)
        advanceUntilIdle()
        assertEquals(2, result.await().value)
        assertFalse(speaking.accept("予算は1万円"))
        state.finish(owner)
    }

    @Test fun anAcknowledgmentReleasesTheAnswerAndRepeatedIdenticalFiltersDoNotRestartRetrieval() = runTest {
        val web = web(this)
        val state = LiveVisualSearch(web)
        val result = async { state.answer(owner, owner.draft, { true }, { observation }) { _, _ -> "候補" } }
        runCurrent()
        assertTrue(update(state, "予算は1万円"))
        runCurrent()
        val id = web.pending!!.id
        assertTrue(update(state, "予算は1万円まで"))
        assertEquals(id, web.pending!!.id)
        assertEquals(1L, state.refinementCount)
        val speech = state.beginContinuation()!!
        complete(web)
        runCurrent()
        assertFalse(result.isCompleted)
        assertFalse(speech.accept("うん"))
        speech.close()
        advanceUntilIdle()
        assertEquals("候補", result.await().value)
        state.finish(owner)
    }

    @Test fun aReadyAnswerTakesPriorityOverAProgressQuestionThatIsStillBeingRecognized() = runTest {
        val web = web(this)
        val state = LiveVisualSearch(web)
        val result = async { state.answer(owner, owner.draft, { true }, { observation }) { _, _ -> "照明の候補" } }
        runCurrent()
        val speech = requireNotNull(state.beginContinuation())
        complete(web)
        runCurrent()
        assertFalse(result.isCompleted)
        assertTrue(speech.accept("いま何を調べてる？"))
        assertNull(state.progressRequest)
        speech.close()
        assertEquals("照明の候補", result.await().value)
    }

    @Test fun finalAnswerWaitsUntilAnInterruptedProgressTrackHasBeenReleased() = runTest {
        val web = web(this)
        val state = LiveVisualSearch(web)
        val result = async { state.answer(owner, owner.draft, { true }, { observation }) { _, _ -> "照明の候補" } }
        runCurrent()
        val queryId = web.pending!!.id
        assertTrue(update(state, "検索はまだ？"))
        val request = requireNotNull(state.progressRequest)
        assertTrue(update(state, "いま何を調べてる？"))
        assertSame(request, state.progressRequest)
        assertEquals(queryId, web.pending!!.id)
        assertEquals(0L, state.refinementCount)
        val releasing = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val voice = object : LiveConversationSpeech {
            override val isSpeaking = MutableStateFlow(false)
            override val offlineVoiceAvailable = MutableStateFlow<Boolean?>(true)
            override fun speak(text: String) = error("Progress has its own clip")
            override fun stop() = Unit
            override fun shutdown() = Unit
            override suspend fun prepareSearchProgress(text: String): FloatArray {
                assertEquals("候補を探しています。", text)
                return floatArrayOf(0.1f)
            }
            override suspend fun playBackchannel(samples: FloatArray) {
                try {
                    awaitCancellation()
                } finally {
                    releasing.complete(Unit)
                    withContext(NonCancellable) { released.await() }
                }
            }
        }
        val progress = launch { state.speakProgress(request, voice) { true } }
        runCurrent()
        assertEquals("候補を探しています。", state.spokenProgress)
        complete(web)
        runCurrent()
        try {
            assertTrue(releasing.isCompleted)
            assertFalse(result.isCompleted)
            assertNull(state.progressRequest)
        } finally {
            released.complete(Unit)
        }
        assertEquals("照明の候補", result.await().value)
        assertTrue(progress.isCancelled)
        assertNull(state.spokenProgress)
    }

    @Test fun removedInitialConditionsAreNotReintroducedByTheAnswerPrompt() = runTest {
        val web = web(this)
        val state = LiveVisualSearch(web)
        val question = "予算1万円以下で日本製の候補を探して"
        val result = async { state.lookup(owner, question, { true }) { observation } }
        runCurrent()
        assertTrue(update(state, "予算は指定しない、国産にこだわらない"))
        runCurrent()
        assertFalse(web.pending!!.request.query.contains("1万円"))
        assertFalse(web.pending!!.request.query.contains("日本製"))
        complete(web)
        advanceUntilIdle()
        assertTrue(result.await().question.contains("指定を外した条件：予算・製造国"))
        assertTrue(result.await().question.contains("当初の依頼による絞り込みも行わない"))
        state.finish(owner)
    }

    @Test fun aClosedOrReplacedSessionCannotReceiveLateFiltersOrPublishAnAnswer() = runTest {
        val web = web(this)
        val state = LiveVisualSearch(web)
        val old = async { state.answer(owner, owner.draft, { true }, { observation }) { _, _ -> "old" } }
        runCurrent()
        val token = state.beginContinuation()!!
        state.clear()
        val next = async { state.lookup(owner.copy(destination = "live:2:model-b"), "新しい画像の候補を探して", { true }) { observation } }
        runCurrent()
        assertFalse(token.isCurrent())
        assertFalse(token.accept("予算は1万円"))
        token.close()
        assertTrue(state.conditions.isEmpty())
        assertTrue(old.isCancelled)
        complete(web)
        advanceUntilIdle()
        assertTrue(next.await().question.contains("新しい画像"))
        state.clear()
    }

    @Test fun aSearchFailureIsReportedAndAnUnrelatedCommandDoesNotBecomeAFilter() = runTest {
        val web = web(this)
        val state = LiveVisualSearch(web)
        val result = async { runCatching { state.answer(owner, owner.draft, { true }, { observation }) { _, _ -> "never" } } }
        runCurrent()
        val id = web.pending!!.id
        assertFalse(update(state, "エアコンを25度にして"))
        assertEquals(id, web.pending!!.id)
        web.failed(id, "検索に接続できませんでした。")
        advanceUntilIdle()
        assertEquals("検索に接続できませんでした。", result.await().exceptionOrNull()?.message)
        assertTrue(state.sources.isEmpty())
        state.finish(owner)
    }

    @Test fun aCompletedSearchCanResumeWithAnObservedSeedWithoutDescribingANewCameraFrame() = runTest {
        val web = web(this)
        val state = LiveVisualSearch(web)
        var descriptions = 0
        val first = async {
            state.answer(owner, owner.draft, { true }, { descriptions++; observation }) { _, _ -> "最初の候補" }
        }
        runCurrent(); complete(web); advanceUntilIdle()
        assertEquals("最初の候補", first.await().value)
        val saved = state.snapshot()!!
        state.finish(owner)
        val nextOwner = owner.copy(draft = "もっと安い候補を探して", destination = "live:1:next-request")
        val seed = saved.copy(conditions = liveSearchConditionUpdates("予算は五千円、日本製を優先、安い順")!!,
            followUp = nextOwner.draft)
        val next = async {
            state.answer(nextOwner, nextOwner.draft, { true }, { error("Reuse the saved image observation") }, seed) { result, _ ->
                assertTrue(result.prompt.contains("今回の追加依頼：もっと安い候補を探して"))
                assertTrue(result.question.contains("五千円以下・日本製・価格の安い順"))
                "新しい条件の候補"
            }
        }
        runCurrent()
        assertTrue(web.pending!!.request.query.contains("シーリングライト"))
        assertTrue(web.pending!!.request.query.contains("五千円以下 日本製 価格の安い順"))
        assertEquals(WebSearchStage.AWAITING_APPROVAL, web.pending!!.stage)
        web.approve(web.pending!!.id)
        complete(web); advanceUntilIdle()
        assertEquals("新しい条件の候補", next.await().value)
        assertEquals(1, descriptions)
        assertEquals(seed.conditions, state.snapshot()!!.conditions)
        state.finish(nextOwner)
    }

    @Test fun aRememberedObservationDoesNotBypassTheNewTurnOwnershipCheck() = runTest {
        val web = web(this)
        val state = LiveVisualSearch(web)
        val seed = LiveVisualSearchSeed(owner.draft, observation = LiveVisualSearchObservation("照明器具", emptyList(), emptyList()))
        val result = runCatching {
            state.answer(owner, owner.draft, { false }, { error("No observation") }, seed) { _, _ -> error("No answer") }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertNull(web.pending)
        assertNull(state.snapshot())
        state.clear()
    }
}
