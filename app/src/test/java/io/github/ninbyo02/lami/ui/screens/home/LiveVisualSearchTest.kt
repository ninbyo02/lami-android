package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import io.github.ninbyo02.lami.skills.web.WebSearchBodyStatus
import io.github.ninbyo02.lami.skills.web.WebSearchHit
import io.github.ninbyo02.lami.skills.web.WebSearchPageReader
import io.github.ninbyo02.lami.skills.web.WebSearchSnapshot
import io.github.ninbyo02.lami.skills.web.WebSearchSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class LiveVisualSearchTest {
    private val owner = WebSearchOwner(45, "この照明をインターネットで検索して", "live:1:model-a")
    private val observation = """{"category":"シーリングライト","features":["丸型","乳白色カバー"],"visible_text":[]}"""
    private val hit = WebSearchHit("メーカー公式の照明", "https://example.org/light", "丸型照明 ABC-123")

    @Test fun anExplicitCameraRequestRunsObservationSearchAndGroundedCandidatePromptInOrder() = runTest {
        val events = mutableListOf<String>()
        val web = WebSearchConversation(this, WebSearchPageReader { page, _ ->
            events += "read"
            WebSearchSource(page, "公式ページの製品名はABC-123です。乳白色カバーの丸型照明です。", WebSearchBodyStatus.READ)
        }, ::testWebSearchSkill)
        val state = LiveVisualSearch(web)
        val task = async {
            state.lookup(owner, owner.draft, { true }) { prompt ->
                events += "observe"
                assertTrue(prompt.contains("メーカー・ブランド・型番を推測しない"))
                observation
            }
        }
        runCurrent()
        assertEquals(LiveVisualSearchStage.SEARCHING, state.stage)
        assertEquals(listOf("observe"), events)
        val pending = web.pending!!
        assertTrue(pending.request.query.contains("シーリングライト"))
        web.obtained(pending.id, WebSearchSnapshot(pending.request.query, listOf(hit)))
        runCurrent()
        assertEquals(listOf("observe"), events)
        web.searchViewReleased(pending.id)
        advanceUntilIdle()
        val result = task.await()
        assertEquals(listOf("observe", "read"), events)
        assertEquals(LiveVisualSearchStage.ANSWERING, state.stage)
        assertEquals(listOf(hit), state.sources.map { it.hit })
        assertTrue(result.evidence.withPrompt(result.prompt).contains("ABC-123"))
        assertTrue(result.prompt.contains("候補を最大3件"))
        assertTrue(result.prompt.contains("型番の印字が見えない場合は断定せず"))
        val answer = result.evidence.finalReply("外観の近い候補はABC-123です。")
        assertTrue(answer.contains(hit.url))
        assertEquals(answer, result.evidence.finalReply(answer))
        assertNull(web.ready)
        state.finish(owner)
        assertNull(state.stage)
        assertEquals(listOf(hit), state.sources.map { it.hit })
    }

    @Test fun closingTheLiveDialogDuringObservationDiscardsLateModelOutputBeforeAnySearch() = runTest {
        val gate = CompletableDeferred<String>()
        val web = WebSearchConversation(this, WebSearchPageReader { _, _ -> error("No search") }, ::testWebSearchSkill)
        val state = LiveVisualSearch(web)
        val task = async { state.lookup(owner, owner.draft, { true }) { gate.await() } }
        runCurrent()
        assertEquals(LiveVisualSearchStage.OBSERVING, state.stage)
        state.clear()
        gate.complete(observation)
        advanceUntilIdle()
        assertTrue(task.isCancelled)
        assertNull(web.pending)
        assertTrue(state.sources.isEmpty())
        assertNull(state.stage)
    }

    @Test fun imageEvidenceFitsTheLocalContextWhileKeepingProductNamesReadStatusAndFullLinks() = runTest {
        val longHit = hit.copy(snippet = "ABC-123 丸型照明。" + "説明文".repeat(300))
        val web = WebSearchConversation(this, WebSearchPageReader { page, _ ->
            WebSearchSource(page, "ABC-123 乳白色のカバー。" + "製品の詳しい説明".repeat(150), WebSearchBodyStatus.READ)
        }, ::testWebSearchSkill)
        val state = LiveVisualSearch(web)
        val task = async { state.lookup(owner, owner.draft, { true }) { observation } }
        runCurrent()
        val pending = web.pending!!
        web.obtained(pending.id, WebSearchSnapshot(pending.request.query, listOf(longHit)))
        web.searchViewReleased(pending.id)
        advanceUntilIdle()
        val result = task.await()
        val source = result.evidence.sources.single()
        assertTrue(source.body!!.startsWith("ABC-123"))
        assertTrue(source.body.length <= 240)
        assertTrue(source.hit.snippet.length <= 240)
        assertEquals(WebSearchBodyStatus.READ, source.bodyStatus)
        assertEquals(longHit.url, source.hit.url)
        assertTrue(result.evidence.finalReply("候補はABC-123です。").contains(longHit.url))
        // The original snapshot is retained for attribution, rather than mutating shared search data.
        assertEquals(longHit, result.evidence.snapshot.hits.single())
        state.finish(owner)
    }

    @Test fun cancellingASearchCannotProvideCandidatesOrLeaveTheCameraTurnWaiting() = runTest {
        val web = WebSearchConversation(this, WebSearchPageReader { _, _ -> error("No read") }, ::testWebSearchSkill)
        val state = LiveVisualSearch(web)
        val task = async { try { state.lookup(owner, owner.draft, { true }) { observation } } finally { state.finish(owner) } }
        runCurrent()
        web.cancel()
        advanceUntilIdle()
        assertTrue(task.isCancelled)
        assertNull(state.stage)
        assertTrue(state.sources.isEmpty())
    }

    @Test fun aReplacementCameraQuestionCannotBeOverwrittenByTheOldSearchOrItsFinallyBlock() = runTest {
        val web = WebSearchConversation(this, WebSearchPageReader { page, _ -> WebSearchSource(page) }, ::testWebSearchSkill)
        val state = LiveVisualSearch(web)
        val old = async { try { state.lookup(owner, owner.draft, { true }) { observation } } finally { state.finish(owner) } }
        runCurrent()
        val oldId = web.pending!!.id
        val nextOwner = owner.copy(destination = "live:2:model-b")
        val next = async { state.lookup(nextOwner, "似た商品の候補を教えて", { true }) { observation } }
        runCurrent()
        assertTrue(old.isCancelled)
        val pending = web.pending!!
        assertNotEquals(oldId, pending.id)
        web.obtained(oldId, WebSearchSnapshot(pending.request.query, listOf(hit)))
        web.searchViewReleased(oldId)
        assertEquals(pending.id, web.pending!!.id)
        web.obtained(pending.id, WebSearchSnapshot(pending.request.query, listOf(hit)))
        web.searchViewReleased(pending.id)
        advanceUntilIdle()
        assertEquals(hit, next.await().evidence.sources.single().hit)
        assertEquals(LiveVisualSearchStage.ANSWERING, state.stage)
        state.finish(nextOwner)
    }

    @Test fun anUnreadablePictureReportsThatNoSearchWasRun() = runTest {
        val web = WebSearchConversation(this, WebSearchPageReader { _, _ -> error("No read") }, ::testWebSearchSkill)
        val state = LiveVisualSearch(web)
        val result = runCatching { state.lookup(owner, owner.draft, { true }) { "画像だけではメーカーは特定できません。" } }
        assertTrue(result.exceptionOrNull() is WebSearchFailedException)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("検索を開始できませんでした"))
        assertNull(web.pending)
        state.finish(owner)
    }

    @Test fun failedSearchIsNotPresentedAsAnIdentifiedProduct() = runTest {
        val web = WebSearchConversation(this, WebSearchPageReader { _, _ -> error("No read") }, ::testWebSearchSkill)
        val state = LiveVisualSearch(web)
        val task = async { runCatching { state.lookup(owner, owner.draft, { true }) { observation } } }
        runCurrent()
        web.failed(web.pending!!.id, "検索に接続できませんでした。")
        advanceUntilIdle()
        assertEquals("検索に接続できませんでした。", task.await().exceptionOrNull()?.message)
        assertTrue(state.sources.isEmpty())
        state.finish(owner)
    }

    @Test fun audioOnlySearchUsesLatestConditionsAndIgnoresTheReplacedBrowserResult() = runBlocking {
        val web = WebSearchConversation(this, WebSearchPageReader { page, _ -> WebSearchSource(page) }, ::testWebSearchSkill)
        val state = LiveVisualSearch(web)
        val question = "今週末、横浜で子ども向けのイベントをネットで調べて"
        val (subject, conditions) = initialLiveTextSearchSubject(liveTextSearchSubject(question, false)!!)
        val seed = LiveVisualSearchSeed(question, conditions, textSubject = subject)
        val canPublish = mutableStateOf(false)
        val requested = async {
            try { state.lookupText(owner, seed, { true }, { canPublish.value }) {} } finally { state.finish(owner) }
        }
        suspend fun next(after: Long? = null) = withTimeout(5_000) {
            while (web.pending?.id.let { it == null || it == after }) delay(10)
            checkNotNull(web.pending)
        }
        val initial = next()
        assertEquals("横浜 子ども向け イベント 今週末", initial.request.query)
        val continuation = requireNotNull(state.beginContinuation())
        assertTrue(continuation.accept("屋内だけで"))
        continuation.close()
        val updated = next(initial.id)
        assertEquals("横浜 子ども向け イベント 今週末 屋内", updated.request.query)
        web.obtained(initial.id, WebSearchSnapshot(initial.request.query, listOf(hit)))
        web.searchViewReleased(initial.id)
        assertEquals(updated.id, web.pending?.id)
        web.obtained(updated.id, WebSearchSnapshot(updated.request.query, listOf(hit)))
        web.searchViewReleased(updated.id)
        withTimeout(5_000) { while (state.stage != LiveVisualSearchStage.ANSWERING) delay(10) }
        assertFalse(requested.isCompleted)
        val later = requireNotNull(state.beginContinuation())
        assertTrue(later.accept("日曜だけで探して"))
        later.close()
        Snapshot.sendApplyNotifications()
        val revised = next(updated.id)
        assertEquals("横浜 子ども向け イベント 日曜 屋内", revised.request.query)
        web.obtained(revised.id, WebSearchSnapshot(revised.request.query, listOf(hit)))
        web.searchViewReleased(revised.id)
        canPublish.value = true
        Snapshot.sendApplyNotifications()
        val result = withTimeout(5_000) { requested.await() }
        assertTrue(result.prompt.contains("最新の検索条件：日曜・屋内"))
        assertTrue(result.evidence.finalReply("候補が見つかりました。").contains(hit.url))
    }

    @Test fun aDeferredImageSearchWaitsForTheConversationAndRevisesTheRetrievedAnswerWithoutObservingAgain() = runBlocking {
        val web = WebSearchConversation(this, WebSearchPageReader { page, _ -> WebSearchSource(page) }, ::testWebSearchSkill)
        val state = LiveVisualSearch(web)
        var descriptions = 0
        val seed = LiveVisualSearchSeed("この写真に似た照明の候補を探して。予算は1万円まで。")
        state.observeImage(owner, seed, { true }, { descriptions++; observation }, {})
        assertNull(web.pending)

        val canPublish = mutableStateOf(false)
        val lookup = async { state.lookupObservedImage(owner) { canPublish.value } }
        suspend fun next(after: Long? = null) = withTimeout(5_000) {
            while (web.pending?.id.let { it == null || it == after }) delay(10)
            checkNotNull(web.pending)
        }
        val first = next()
        assertTrue(first.request.query.contains("1万円以下"))
        web.obtained(first.id, WebSearchSnapshot(first.request.query, listOf(hit)))
        web.searchViewReleased(first.id)
        withTimeout(5_000) { while (state.stage != LiveVisualSearchStage.ANSWERING) delay(10) }
        assertFalse(lookup.isCompleted)

        val speech = requireNotNull(state.beginContinuation())
        canPublish.value = true
        Snapshot.sendApplyNotifications()
        assertTrue(speech.accept("予算は五千円まで"))
        speech.close()
        val revised = next(first.id)
        assertTrue(revised.request.query.contains("シーリングライト"))
        assertTrue(revised.request.query.contains("五千円以下"))
        web.obtained(revised.id, WebSearchSnapshot(revised.request.query, listOf(hit)))
        web.searchViewReleased(revised.id)
        val ready = withTimeout(5_000) { lookup.await() }

        val generating = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val finalized = async {
            state.answerObservedImage(owner, ready) { result, stillCurrent ->
                if (result.revision == ready.revision) {
                    generating.complete(Unit)
                    proceed.await()
                    assertFalse(stillCurrent())
                }
                result
            }
        }
        withTimeout(5_000) { generating.await() }
        val duringAnswer = requireNotNull(state.beginContinuation())
        assertTrue(duringAnswer.accept("白いものがいい"))
        duringAnswer.close()
        proceed.complete(Unit)
        val last = next(revised.id)
        assertTrue(last.request.query.contains("五千円以下 白"))
        val finalHit = hit.copy(title = "白い照明の候補", url = "https://example.org/white")
        web.obtained(last.id, WebSearchSnapshot(last.request.query, listOf(finalHit)))
        web.searchViewReleased(last.id)
        val answer = withTimeout(5_000) { finalized.await() }
        assertTrue(answer.question.contains("五千円以下・白"))
        assertEquals(listOf(finalHit), answer.value.evidence.sources.map { it.hit })
        assertEquals(1, descriptions)
        state.finish(owner)
    }

    @Test fun turningOffTheCameraDiscardsAnImageSearchBeforeAnswerGeneration() = runTest {
        val web = WebSearchConversation(this, WebSearchPageReader { page, _ -> WebSearchSource(page) }, ::testWebSearchSkill)
        val state = LiveVisualSearch(web)
        state.observeImage(owner, LiveVisualSearchSeed(owner.draft), { true }, { observation }, {})
        val deferred = async { state.lookupObservedImage(owner) { false } }
        runCurrent()
        val first = requireNotNull(web.pending)
        state.clearImage()
        web.obtained(first.id, WebSearchSnapshot(first.request.query, listOf(hit)))
        web.searchViewReleased(first.id)
        advanceUntilIdle()
        assertTrue(deferred.isCancelled)
        assertTrue(state.sources.isEmpty())
        assertNull(state.stage)
    }

    @Test fun audioOnlySearchRequiresApprovalBeforeSendingTermsFromAnEarlierTurn() = runBlocking {
        val web = WebSearchConversation(this, WebSearchPageReader { _, _ -> error("No page request") }, ::testWebSearchSkill)
        val state = LiveVisualSearch(web)
        val followUp = owner.copy(draft = "それの開館時間をネットで調べて")
        val seed = LiveVisualSearchSeed(followUp.draft, textSubject = "それの開館時間", previousTopic = "中央図書館")
        val lookup = async { state.lookupText(followUp, seed, isCurrent = { true }, onStage = {}) }
        try {
            val pending = withTimeout(5_000) {
                while (web.pending == null) delay(10)
                requireNotNull(web.pending)
            }
            assertEquals("中央図書館 開館時間", pending.request.query)
            assertEquals(WebSearchStage.AWAITING_APPROVAL, pending.stage)
            assertFalse(pending.canBrowse)
        } finally {
            lookup.cancelAndJoin()
            state.finish(followUp)
        }
    }
}
