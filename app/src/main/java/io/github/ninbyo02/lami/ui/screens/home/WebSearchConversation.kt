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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal enum class WebSearchStage { SEARCHING, CONFIRMING, READING }
internal data class PendingWebSearch(
    val id: Long,
    val owner: WebSearchOwner,
    val request: WebSearchRequest,
    val skill: WebSearchSkill,
    val stage: WebSearchStage = WebSearchStage.SEARCHING,
    val snapshot: WebSearchSnapshot? = null,
)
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
    private var serial = 0L
    private var reading: Job? = null
    val busy: Boolean get() = pending != null
    val statusTitle: String? get() = when (pending?.stage) {
        WebSearchStage.SEARCHING -> "ウェブ検索中"
        WebSearchStage.CONFIRMING -> "検索の確認待ち"
        WebSearchStage.READING -> "検索したページを確認中"
        null -> null
    }

    fun start(owner: WebSearchOwner, request: WebSearchRequest) {
        cancel()
        val skill = try { tools.prepare(request) } catch (_: Exception) {
            failure = FailedWebSearch(owner, request.query, "検索スキルを読み込めないか、検索語を確認できませんでした。検索は開始していません。")
            return
        }
        pending = PendingWebSearch(++serial, owner, request, skill)
    }

    fun confirm(id: Long) {
        val current = pending?.takeIf { it.id == id && it.stage != WebSearchStage.READING } ?: return
        pending = current.copy(stage = WebSearchStage.CONFIRMING)
    }

    fun obtained(id: Long, snapshot: WebSearchSnapshot) {
        val current = pending?.takeIf { it.id == id && it.stage != WebSearchStage.READING } ?: return
        if (snapshot.query != current.request.query || snapshot.hits.isEmpty()) return
        pending = current.copy(stage = WebSearchStage.READING, snapshot = snapshot)
    }

    /** Start the bounded body requests only after the browser view has actually been released. */
    fun searchViewReleased(id: Long) {
        val current = pending?.takeIf { it.id == id && it.stage == WebSearchStage.READING } ?: return
        if (reading != null) return
        val snapshot = current.snapshot ?: return
        reading = scope.launch {
            val context = tools.extract(snapshot, current.skill)
            if (pending?.id != id || pending?.owner != current.owner) return@launch
            ready = PreparedWebSearch(id, current.owner, context)
            pending = null
            reading = null
        }
    }

    fun failed(id: Long, message: String) {
        val current = pending?.takeIf { it.id == id } ?: return
        cancel()
        failure = FailedWebSearch(current.owner, current.request.query, message)
    }

    fun takeReady(owner: WebSearchOwner): WebSearchContext? {
        val result = ready?.takeIf { it.owner == owner } ?: return null
        ready = null
        return result.context
    }

    fun invalidateUnless(owner: WebSearchOwner?) {
        if (pending?.owner?.let { it != owner } == true || ready?.owner?.let { it != owner } == true ||
            failure?.owner?.let { it != owner } == true) cancel()
    }

    fun cancel() {
        serial++
        reading?.cancel()
        reading = null
        pending = null
        ready = null
        failure = null
    }
}

/** Isolated verification can supply search data without sending a real query or operating an appliance. */
internal data class WebSearchHomeBindings(
    val search: suspend (WebSearchRequest) -> WebSearchSnapshot,
    val pageReader: WebSearchPageReader,
)
internal val LocalWebSearchHomeBindings = staticCompositionLocalOf<WebSearchHomeBindings?> { null }
