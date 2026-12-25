package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.web.WebSearchContext
import io.github.ninbyo02.lami.skills.web.WebSearchRequest
import io.github.ninbyo02.lami.skills.web.WebSearchSnapshot
import io.github.ninbyo02.lami.skills.web.WebSearchPageReader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.ninbyo02.lami.skills.web.WebSearchTools
import io.github.ninbyo02.lami.skills.web.WebSearchSkill
import io.github.ninbyo02.lami.skills.web.inferWebSearchRequest
import io.github.ninbyo02.lami.skills.web.webSearchLooksSensitive
import io.github.ninbyo02.lami.skills.web.webSearchQueryProblem
import io.github.ninbyo02.lami.skills.web.webSearchRoutingText
import io.github.ninbyo02.lami.skills.web.webSearchSubject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

internal enum class WebSearchStage { AWAITING_APPROVAL, SEARCHING, CONFIRMING, READING }
internal data class PendingWebSearch(
    val id: Long,
    val owner: WebSearchOwner,
    val request: WebSearchRequest,
    val skill: WebSearchSkill,
    val stage: WebSearchStage = WebSearchStage.SEARCHING,
    val snapshot: WebSearchSnapshot? = null,
) {
    val canBrowse: Boolean get() = stage == WebSearchStage.SEARCHING || stage == WebSearchStage.CONFIRMING
}
internal data class PreparedWebSearch(val id: Long, val owner: WebSearchOwner, val context: WebSearchContext)
internal data class FailedWebSearch(val owner: WebSearchOwner, val query: String, val message: String)

/** The owner is checked again when the WebView and page readers complete, and once more before submission. */
internal class WebSearchConversation(
    private val scope: CoroutineScope,
    reader: WebSearchPageReader,
    loadSkill: () -> WebSearchSkill,
) {
    private val tools = WebSearchTools(reader, loadSkill)
    var pending by mutableStateOf<PendingWebSearch?>(null)
        private set
    var ready by mutableStateOf<PreparedWebSearch?>(null)
        private set
    var failure by mutableStateOf<FailedWebSearch?>(null)
        private set
    var planningOwner by mutableStateOf<WebSearchOwner?>(null)
        private set
    private var serial = 0L
    private var planning: Job? = null
    private var reading: Job? = null
    private var awaiting: Pair<Long, CompletableDeferred<WebSearchContext>>? = null
    val busy: Boolean get() = planningOwner != null || pending != null
    val statusTitle: String? get() = if (planningOwner != null) "検索語を整理中" else when (pending?.stage) {
        WebSearchStage.AWAITING_APPROVAL -> "検索語の送信確認待ち"
        WebSearchStage.SEARCHING -> "ウェブ検索中"
        WebSearchStage.CONFIRMING -> "検索の確認待ち"
        WebSearchStage.READING -> "検索したページを確認中"
        null -> null
    }

    fun start(owner: WebSearchOwner, request: WebSearchRequest) {
        cancel()
        startPrepared(owner, request)
    }

    fun startInferred(owner: WebSearchOwner, selected: Boolean, previousTopic: String?) {
        cancel()
        val explicitSubject = webSearchSubject(owner.draft)
        if (explicitSubject == null && !selected) return
        val subject = explicitSubject ?: webSearchSubject(owner.draft, selected = true) ?: return
        val id = serial
        planningOwner = owner
        planning = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val request = inferWebSearchRequest(subject, previousTopic)
                if (serial == id) startPrepared(owner, request, needsApproval = explicitSubject == null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (serial == id) failure = FailedWebSearch(owner, "", "検索語を作れませんでした。検索したい対象を指定してください。")
            } finally {
                if (planningOwner == owner && planning === coroutineContext[Job]) {
                    planning = null
                    planningOwner = null
                }
            }
        }
        planning?.start()
    }

    private fun startPrepared(owner: WebSearchOwner, request: WebSearchRequest, needsApproval: Boolean = false) {
        webSearchQueryProblem(request)?.let {
            failure = FailedWebSearch(owner, "", it)
            return
        }
        val awaitApproval = needsApproval || request.requiresApproval ||
            webSearchLooksSensitive(owner.draft) || webSearchLooksSensitive(request.query)
        val skill = try { tools.prepare(request) } catch (_: Exception) {
            failure = FailedWebSearch(owner, request.query.takeUnless { awaitApproval }.orEmpty(),
                "検索スキルを読み込めないか、検索語を確認できませんでした。検索は開始していません。")
            return
        }
        val stage = if (awaitApproval) WebSearchStage.AWAITING_APPROVAL else WebSearchStage.SEARCHING
        pending = PendingWebSearch(++serial, owner, request, skill, stage)
    }

    /** A camera turn can await the same browser/extraction path without borrowing the text composer. */
    suspend fun search(owner: WebSearchOwner, request: WebSearchRequest): WebSearchContext {
        cancel()
        if (webSearchRoutingText(owner.draft) == null) throw WebSearchFailedException("この発話ではウェブ検索を開始しませんでした。")
        startPrepared(owner, request, needsApproval = webSearchSubject(owner.draft) == null)
        val id = pending?.id ?: throw WebSearchFailedException(failure?.message ?: "検索を開始できませんでした。")
        val result = CompletableDeferred<WebSearchContext>()
        awaiting = id to result
        try {
            return result.await()
        } finally {
            if (awaiting?.first == id) {
                awaiting = null
                cancel()
            }
        }
    }

    fun approve(id: Long) {
        val current = pending?.takeIf { it.id == id && it.stage == WebSearchStage.AWAITING_APPROVAL } ?: return
        pending = current.copy(stage = WebSearchStage.SEARCHING)
    }

    fun confirm(id: Long) {
        val current = pending?.takeIf { it.id == id && it.stage == WebSearchStage.SEARCHING } ?: return
        pending = current.copy(stage = WebSearchStage.CONFIRMING)
    }

    fun obtained(id: Long, snapshot: WebSearchSnapshot) {
        val current = pending?.takeIf { it.id == id && it.canBrowse } ?: return
        if (snapshot.query != current.request.query || snapshot.hits.isEmpty()) return
        pending = current.copy(stage = WebSearchStage.READING, snapshot = snapshot)
    }

    /** Start the bounded body requests only after the browser view has actually been released. */
    fun searchViewReleased(id: Long) {
        val current = pending?.takeIf { it.id == id && it.stage == WebSearchStage.READING } ?: return
        if (reading != null) return
        val snapshot = current.snapshot ?: return
        reading = scope.launch {
            try {
                val context = tools.extract(snapshot, current.skill, current.owner.draft)
                if (pending?.id != id || pending?.owner != current.owner) return@launch
                val waiter = awaiting?.takeIf { it.first == id }
                if (waiter == null) ready = PreparedWebSearch(id, current.owner, context)
                pending = null
                reading = null
                if (waiter != null) {
                    awaiting = null
                    waiter.second.complete(context)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed(id, "検索結果の資料を確認できませんでした。もう一度お試しください。")
            }
        }
    }

    fun failed(id: Long, message: String) {
        val current = pending?.takeIf { it.id == id } ?: return
        if (current.stage == WebSearchStage.AWAITING_APPROVAL) return
        val waiter = awaiting?.takeIf { it.first == id }
        if (waiter != null) awaiting = null
        cancel()
        failure = FailedWebSearch(current.owner, current.request.query, message)
        waiter?.second?.completeExceptionally(WebSearchFailedException(message))
    }

    fun takeReady(owner: WebSearchOwner): WebSearchContext? {
        val result = ready?.takeIf { it.owner == owner } ?: return null
        ready = null
        return result.context
    }

    fun invalidateUnless(owner: WebSearchOwner?) {
        if (planningOwner?.let { it != owner } == true || pending?.owner?.let { it != owner } == true || ready?.owner?.let { it != owner } == true ||
            failure?.owner?.let { it != owner } == true) cancel()
    }

    fun cancel() {
        serial++
        planning?.cancel()
        planning = null
        planningOwner = null
        val waiter = awaiting
        awaiting = null
        waiter?.second?.cancel(CancellationException("検索を中止しました。"))
        reading?.cancel()
        reading = null
        pending = null
        ready = null
        failure = null
    }
}

internal class WebSearchFailedException(message: String) : Exception(message)

/** Isolated verification can supply search data without sending a real query or operating an appliance. */
internal data class WebSearchHomeBindings(
    val search: suspend (WebSearchRequest) -> WebSearchSnapshot,
    val pageReader: WebSearchPageReader,
)
internal val LocalWebSearchHomeBindings = staticCompositionLocalOf<WebSearchHomeBindings?> { null }
