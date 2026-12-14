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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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
        state.startInferred(owner, selected = false, previousTopic = null)
        assertTrue(state.busy)
        assertNull(state.pending)
        state.invalidateUnless(owner.copy(draft = "別の質問"))
        advanceUntilIdle()
        assertFalse(state.busy)
        assertNull(state.pending)
        assertNull(state.failure)
    }

    @Test fun theComposerRejectsDenialsAndQuotedCommandsBeforePreparingAnyBrowser() = runBlocking {
        var skillLoads = 0
        val state = WebSearchConversation(this, WebSearchPageReader { _, _ -> error("No page request") }) {
            skillLoads++
            testWebSearchSkill()
        }
        for (draft in listOf(
            "このダミートークンはネットで調べないで、要点を探して",
            "ネットで調べて、という表現の意味を教えて",
            "「ネットで検索して」と書きました",
            "インターネットで検索できますか？",
        )) {
            for (selected in listOf(false, true)) {
                state.startInferred(owner.copy(draft = draft), selected, previousTopic = "以前の話")
                assertFalse(draft, state.busy)
                assertNull(draft, state.pending)
            }
        }
        assertEquals(0, skillLoads)
        state.startInferred(owner, selected = false, previousTopic = null)
        val pending = state.awaitPlannedSearch()
        assertEquals(1, skillLoads)
        assertEquals("図書館", pending.request.query)
        assertTrue(pending.canBrowse)
    }

    @Test fun ambiguousQueriesCannotOpenTheBrowserUntilThatQueryIsApproved() = runBlocking {
        var reads = 0
        val state = WebSearchConversation(this, WebSearchPageReader { hit, _ ->
            reads++
            WebSearchSource(hit)
        }, ::testWebSearchSkill)
        state.startInferred(owner.copy(draft = "図書館"), selected = true, previousTopic = null)
        val pending = state.awaitPlannedSearch()
        assertEquals("図書館", pending.request.query)
        assertEquals(WebSearchStage.AWAITING_APPROVAL, pending.stage)
        assertFalse(pending.canBrowse)

        state.confirm(pending.id)
        state.obtained(pending.id, snapshot)
        state.searchViewReleased(pending.id)
        state.approve(pending.id - 1)
        assertSame(pending, state.pending)
        assertEquals(0, reads)
        assertNull(state.ready)

        state.approve(pending.id)
        assertTrue(state.pending!!.canBrowse)
        state.obtained(pending.id, snapshot)
        state.searchViewReleased(pending.id)
        withTimeout(5_000) { while (state.busy) delay(10) }
        assertEquals(2, reads)
        assertNotNull(state.ready)
    }

    @Test fun aPossibleCredentialRequiresApprovalEvenWithAnExplicitCommand() = runBlocking {
        val state = WebSearchConversation(this, WebSearchPageReader { _, _ -> error("No page request") }, ::testWebSearchSkill)
        val withCredential = owner.copy(draft = "APIキーは EXAMPLE_ONLY_TOKEN_123456。図書館をネットで調べて")
        state.startInferred(withCredential, selected = false, previousTopic = null)
        val pending = state.awaitPlannedSearch()
        assertEquals("図書館", pending.request.query)
        assertFalse(pending.canBrowse)
        state.invalidateUnless(owner)
        state.approve(pending.id)
        assertNull(state.pending)
    }

    private suspend fun WebSearchConversation.awaitPlannedSearch(): PendingWebSearch = withTimeout(5_000) {
        while (planningOwner != null) delay(10)
        requireNotNull(pending)
    }

    @Test fun anInferredCameraQueryWaitsForApprovalAndAReportedCommandCannotStartIt() = runTest {
        val web = WebSearchConversation(this, WebSearchPageReader { _, _ -> error("No page request") }, ::testWebSearchSkill)
        val ambiguous = owner.copy(draft = "この照明のメーカーを教えて")
        val lookup = async { web.search(ambiguous, request) }
        runCurrent()
        assertEquals(WebSearchStage.AWAITING_APPROVAL, web.pending?.stage)
        assertFalse(lookup.isCompleted)
        lookup.cancelAndJoin()
        assertNull(web.pending)
        val blocked = runCatching { web.search(owner.copy(draft = "「何かをネットで検索して」と言われた"), request) }
        assertTrue(blocked.exceptionOrNull() is WebSearchFailedException)
        assertNull(web.pending)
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
        state.start(owner, request.copy(requiresApproval = true))
        assertNull(state.pending)
        assertEquals("", state.failure!!.query)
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
