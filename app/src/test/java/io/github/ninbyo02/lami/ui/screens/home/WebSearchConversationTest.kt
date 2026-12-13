package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.web.WebSearchRequest
import io.github.ninbyo02.lami.skills.web.WebSearchHit
import io.github.ninbyo02.lami.skills.web.WebSearchSnapshot
import io.github.ninbyo02.lami.skills.web.WebSearchSource
import io.github.ninbyo02.lami.skills.web.WebSearchBodyStatus
import io.github.ninbyo02.lami.skills.web.WebSearchPageReader
import io.github.ninbyo02.lami.ui.components.InferenceTarget

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WebSearchConversationTest {
    private val owner = WebSearchOwner(1, "図書館をネットで調べて", "/models/local.bin")
    private val request = WebSearchRequest("図書館")
    private val snapshot = WebSearchSnapshot("図書館", (1..3).map { WebSearchHit("資料$it", "https://example.org/page$it", "説明$it") })

    @Test fun aCameraCallerAwaitsTheSameVerifiedSourcesWithoutPreparingAComposerSubmission() = runTest {
        var reads = 0
        val state = WebSearchConversation(this, WebSearchPageReader { hit, _ -> reads++; WebSearchSource(hit, "本文", WebSearchBodyStatus.READ) }, ::testWebSearchSkill)
        val lookup = async { state.search(owner, request) }
        runCurrent()
        val id = state.pending!!.id
        state.obtained(id, snapshot)
        runCurrent()
        assertFalse(lookup.isCompleted)
        assertEquals(0, reads)
        state.searchViewReleased(id)
        advanceUntilIdle()
        assertEquals(3, lookup.await().sources.size)
        assertEquals(2, reads)
        assertNull(state.ready)
        assertNull(state.pending)
        assertNull(state.takeReady(owner))
    }

    @Test fun cancellingTheCameraCallerReleasesItsBrowserAndAnyWaitingPageReads() = runTest {
        val state = WebSearchConversation(this, WebSearchPageReader { hit, _ -> WebSearchSource(hit) }, ::testWebSearchSkill)
        val lookup = async { state.search(owner, request) }
        runCurrent()
        assertNotNull(state.pending)
        lookup.cancelAndJoin()
        assertNull(state.pending)
        assertNull(state.ready)
    }

    @Test fun browserFailureCompletesTheWaitingCameraTurnInsteadOfHanging() = runTest {
        val state = WebSearchConversation(this, WebSearchPageReader { hit, _ -> WebSearchSource(hit) }, ::testWebSearchSkill)
        val lookup = async { runCatching { state.search(owner, request) } }
        runCurrent()
        state.failed(state.pending!!.id, "検索に接続できませんでした。")
        advanceUntilIdle()
        val failure = lookup.await().exceptionOrNull()
        assertTrue(failure is WebSearchFailedException)
        assertEquals("検索に接続できませんでした。", failure!!.message)
        assertFalse(state.busy)
    }

    @Test fun unusableExtractedSourcesAlsoCompleteTheCameraTurnWithAnError() = runTest {
        val state = WebSearchConversation(this, WebSearchPageReader { hit, _ -> WebSearchSource(hit) }, ::testWebSearchSkill)
        val lookup = async { runCatching { state.search(owner, request) } }
        runCurrent()
        val id = state.pending!!.id
        state.obtained(id, WebSearchSnapshot(request.query, listOf(WebSearchHit("非公開", "https://router.local/", "x"))))
        state.searchViewReleased(id)
        advanceUntilIdle()
        assertTrue(lookup.await().exceptionOrNull() is WebSearchFailedException)
        assertFalse(state.busy)
    }

    @Test fun pageReadsWaitForWebViewReleaseAndTheSamePreparedAnswerCanOnlyBeClaimedOnce() = runTest {
        var reads = 0
        val state = WebSearchConversation(this, WebSearchPageReader { hit, _ -> reads++; WebSearchSource(hit, "確認した本文", WebSearchBodyStatus.READ) }, ::testWebSearchSkill)
        state.start(owner, request)
        val id = state.pending!!.id
        state.obtained(id, snapshot)
        runCurrent()
        assertEquals(0, reads)
        assertNull(state.ready)
        state.searchViewReleased(id)
        advanceUntilIdle()
        assertEquals(2, reads)
        assertFalse(state.busy)
        val context = state.takeReady(owner)!!
        assertEquals(3, context.sources.size)
        assertEquals(WebSearchBodyStatus.NOT_READ, context.sources.last().bodyStatus)
        assertNull(state.takeReady(owner))
    }

    @Test fun anOldPageCannotAnswerAfterCancelOrInAnotherChatOrWithAnotherModel() = runTest {
        val state = WebSearchConversation(this, WebSearchPageReader { hit, _ -> WebSearchSource(hit) }, ::testWebSearchSkill)
        state.start(owner, request)
        val old = state.pending!!.id
        state.cancel()
        state.start(owner.copy(chatId = 2), request)
        val current = state.pending!!.id
        state.obtained(old, snapshot)
        state.searchViewReleased(old)
        advanceUntilIdle()
        assertEquals(current, state.pending!!.id)
        assertNull(state.ready)
        state.obtained(current, snapshot)
        state.searchViewReleased(current)
        advanceUntilIdle()
        assertNull(state.takeReady(owner))
        state.invalidateUnless(owner.copy(chatId = 2, destination = "/models/other.bin"))
        assertNull(state.ready)
    }

    @Test fun editingTheDraftWhilePagesLoadCancelsThePendingSubmission() = runTest {
        val gate = CompletableDeferred<Unit>()
        val state = WebSearchConversation(this, WebSearchPageReader { hit, _ -> gate.await(); WebSearchSource(hit) }, ::testWebSearchSkill)
        state.start(owner, request)
        val id = state.pending!!.id
        state.obtained(id, snapshot)
        state.searchViewReleased(id)
        runCurrent()
        state.invalidateUnless(owner.copy(draft = "別の質問"))
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(state.busy)
        assertNull(state.ready)
    }

    @Test fun changingTheDraftDuringKeywordPlanningClearsTheTurnBeforeOpeningABrowser() = runTest {
        val state = WebSearchConversation(this, WebSearchPageReader { _, _ -> error("No page request") }) {
            error("No browser should open for the changed draft")
        }
        state.startInferred(owner, "図書館の開館時間", null)
        assertTrue(state.busy)
        assertNull(state.pending)
        state.invalidateUnless(owner.copy(draft = "別の質問"))
        advanceUntilIdle()
        assertFalse(state.busy)
        assertNull(state.pending)
        assertNull(state.failure)
    }

    @Test fun slowOrFailedPagesRemainExplicitlyUnreadAndDoNotDiscardTheSearchResults() = runTest {
        val state = WebSearchConversation(this, WebSearchPageReader { hit, _ ->
            if (hit.url.endsWith("1")) throw IOException("blocked")
            delay(20_000)
            WebSearchSource(hit, "遅すぎる本文", WebSearchBodyStatus.READ)
        }, ::testWebSearchSkill)
        state.start(owner, request)
        val id = state.pending!!.id
        state.obtained(id, snapshot)
        state.searchViewReleased(id)
        advanceUntilIdle()
        assertEquals(listOf(WebSearchBodyStatus.UNAVAILABLE, WebSearchBodyStatus.UNAVAILABLE, WebSearchBodyStatus.NOT_READ),
            state.takeReady(owner)!!.sources.map { it.bodyStatus })
    }

    @Test fun confirmationNeverSubmitsAnAnswerOrStartsPageFetches() = runTest {
        var reads = 0
        val state = WebSearchConversation(this, WebSearchPageReader { hit, _ -> reads++; WebSearchSource(hit) }, ::testWebSearchSkill)
        state.start(owner, request)
        val id = state.pending!!.id
        state.confirm(id)
        state.searchViewReleased(id)
        advanceUntilIdle()
        assertEquals(WebSearchStage.CONFIRMING, state.pending!!.stage)
        assertEquals(0, reads)
        state.failed(id, "確認できませんでした")
        assertFalse(state.busy)
        assertNull(state.ready)
        assertEquals(owner, state.failure!!.owner)
    }

    @Test fun aMissingBundledSkillStopsBeforeOpeningASearchOrReadingAnyPage() = runTest {
        val state = WebSearchConversation(this, WebSearchPageReader { _, _ -> error("No page request") }) {
            throw IOException("Missing skill")
        }
        state.start(owner, request)
        advanceUntilIdle()
        assertNull(state.pending)
        assertNull(state.ready)
        assertEquals(request.query, state.failure!!.query)
    }

    @Test fun serverModelAndEndpointChangesInvalidateAPreparedSearchExactlyLikeLocalModelChanges() = runTest {
        val destination = webSearchDestination(InferenceTarget.SERVER, null, "http://pc:18080", "strata", "model-a")
        val remote = owner.copy(destination = destination)
        val state = WebSearchConversation(this, WebSearchPageReader { hit, _ -> WebSearchSource(hit) }, ::testWebSearchSkill)
        state.start(remote, request)
        val id = state.pending!!.id
        state.obtained(id, snapshot)
        state.searchViewReleased(id)
        advanceUntilIdle()
        assertEquals(testWebSearchSkill().version, state.ready!!.context.skill.version)
        assertTrue(state.ready!!.context.note().contains(testWebSearchSkill().instructions))
        state.invalidateUnless(remote.copy(destination = webSearchDestination(InferenceTarget.SERVER, null, "http://pc:18080", "strata", "model-b")))
        assertNull(state.ready)
        assertNotEquals(destination, webSearchDestination(InferenceTarget.SERVER, null, "http://other:18080", "strata", "model-a"))
        assertNotEquals(destination, webSearchDestination(InferenceTarget.LOCAL, "/models/model-a", "", "", null))
    }
}
