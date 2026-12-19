package io.github.ninbyo02.lami.ui.screens.home

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.skills.web.LocalResearch
import io.github.ninbyo02.lami.skills.web.RESEARCH_HITS_PER_SEARCH
import io.github.ninbyo02.lami.skills.web.RESEARCH_TOPIC_LIMIT
import io.github.ninbyo02.lami.skills.web.ResearchCandidate
import io.github.ninbyo02.lami.skills.web.ResearchProgress
import io.github.ninbyo02.lami.skills.web.ResearchReportStore
import io.github.ninbyo02.lami.skills.web.ResearchRoute
import io.github.ninbyo02.lami.skills.web.ResearchSearchPhase
import io.github.ninbyo02.lami.skills.web.SavedResearch
import io.github.ninbyo02.lami.skills.web.searchResearchCrossref
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalResearchDialog(
    initialTopic: String,
    modelAvailable: Boolean,
    canStart: () -> Boolean,
    newModel: () -> RemoteControlChatModel,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { ResearchReportStore(context.filesDir.resolve("research")) }
    val web = remember { ResearchWebSearch() }
    var input by remember { mutableStateOf(initialTopic.take(RESEARCH_TOPIC_LIMIT)) }
    var job by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableStateOf<ResearchProgress?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf<SavedResearch?>(null) }
    var exporting by remember { mutableStateOf<SavedResearch?>(null) }
    val running = progress != null

    LaunchedEffect(store) {
        val latest = store.latest()
        if (saved == null) saved = latest
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) job?.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    fun start() {
        if (running || input.isBlank() || !modelAvailable || !canStart()) return
        if (RemoteControlChatModelLease.busy.value || RemoteControlChatModelLease.normalDraining.value) return
        val topic = input
        focus.clearFocus()
        keyboard?.hide()
        message = null
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                progress = ResearchProgress.Planning
                val run = RemoteControlChatModelLease.run {
                    val model = LocalResearchModel(context, newModel())
                    try {
                        LocalResearch(model::generate, web::search).run(topic) { progress = it }
                    } finally {
                        withContext(NonCancellable) { model.finishSession() }
                    }
                }
                progress = ResearchProgress.Saving
                saved = store.save(run)
            } catch (cancelled: CancellationException) {
                message = "調査を中止しました。"
                throw cancelled
            } catch (_: Exception) {
                message = "調査を完了できませんでした。モデルの状態と端末の空き容量を確認してください。"
            } finally {
                progress = null
            }
        }
    }

    fun export(uri: android.net.Uri?, zip: Boolean) {
        val result = exporting
        exporting = null
        if (uri == null || result == null) return
        scope.launch {
            message = try {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output ->
                        if (zip) result.writeZip(output)
                        else result.report.inputStream().use { it.copyTo(output) }
                    }
                }
                "保存しました。"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                "選択した場所に保存できませんでした。"
            }
        }
    }

    val htmlLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { export(it, false) }
    val zipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { export(it, true) }
    AlertDialog(
        onDismissRequest = { if (running) job?.cancel() else onDismiss() },
        title = { Text("深掘り調査") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!running) {
                    Text("端末のモデルで調査します。検索語は DuckDuckGo と Crossref に送信されます。")
                    OutlinedTextField(
                        value = input,
                        onValueChange = { if (it.length <= RESEARCH_TOPIC_LIMIT) input = it },
                        modifier = Modifier.fillMaxWidth().testTag("local-research-topic"),
                        label = { Text("調べたいこと") },
                        minLines = 2, maxLines = 5,
                    )
                    if (!modelAvailable) Text("ローカルモデルを設定すると調査を開始できます。")
                }
                progress?.let { step ->
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(step.label(), modifier = Modifier.testTag("local-research-progress"))
                }
                web.pending?.let { request ->
                    key(request) {
                        if (request.confirmation) Text("検索を続けるには、DuckDuckGo の画面で確認してください。")
                        DuckDuckGoSearchView(
                            query = request.query,
                            onResults = { snapshot -> request.result.complete(snapshot.hits.map { ResearchCandidate(it.title, it.url) }) },
                            onConfirmation = { request.confirmation = true },
                            onFailure = { request.result.completeExceptionally(IllegalStateException(it)) },
                            onReleased = { request.result.completeExceptionally(IllegalStateException("Search view closed")) },
                            modifier = Modifier.fillMaxWidth().height(if (request.confirmation) 260.dp else 96.dp),
                            maxResults = RESEARCH_HITS_PER_SEARCH,
                            acceptEmpty = true,
                        )
                    }
                }
                if (!running) saved?.let { result ->
                    Text(result.topic, style = MaterialTheme.typography.titleSmall, maxLines = 2)
                    Text(
                        "検索 ${result.searches} 回（未完了 ${result.failedSearches} 回） · 本文 ${result.documents} 件 · 引用 ${result.quotes} 件",
                        modifier = Modifier.testTag("local-research-counts"),
                    )
                    Text(
                        if (result.probeTotal == null) "飽和確認未完了"
                        else "既知 ${result.probeKnown}/${result.probeTotal} 件 · ${if (result.saturated) "飽和" else "保留"}",
                    )
                    Text("${result.stop.label} · 未充足の論点 ${result.unresolved} 件")
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = {
                            exporting = result
                            htmlLauncher.launch("${result.filename}.html")
                        }) { Text("HTMLを保存") }
                        TextButton(onClick = {
                            exporting = result
                            zipLauncher.launch("${result.filename}.zip")
                        }) { Text("記録付きZIP") }
                    }
                }
                message?.let { Text(it) }
            }
        },
        confirmButton = {
            if (!running) TextButton(
                onClick = ::start, enabled = input.isNotBlank() && modelAvailable && canStart(),
                modifier = Modifier.testTag("local-research-start"),
            ) { Text("調査を開始") }
        },
        dismissButton = {
            TextButton(onClick = { if (running) job?.cancel() else onDismiss() }) {
                Text(if (running) "中止" else "閉じる")
            }
        },
    )
}

private class ResearchWebRequest(val query: String) {
    val result = CompletableDeferred<List<ResearchCandidate>>()
    var confirmation by mutableStateOf(false)
}

private class ResearchWebSearch {
    var pending by mutableStateOf<ResearchWebRequest?>(null)
        private set

    suspend fun search(route: ResearchRoute, query: String): List<ResearchCandidate> {
        if (route == ResearchRoute.SCHOLARLY) return searchResearchCrossref(query)
        check(pending == null)
        val request = ResearchWebRequest(query)
        pending = request
        return try {
            request.result.await()
        } finally {
            pending = null
            request.result.cancel()
        }
    }
}

private fun ResearchProgress.label(): String = when (this) {
    ResearchProgress.Planning -> "ローカルモデルで検索語を整理中…"
    is ResearchProgress.Searching -> {
        val phase = if (attempt.phase == ResearchSearchPhase.PROBE) "飽和確認" else "探索"
        "$phase · 検索 ${attempt.number} 回目 · ${attempt.route.label}\n${attempt.query}"
    }
    is ResearchProgress.Reading -> "資料の本文を取得中…（取得済み $count 件）"
    is ResearchProgress.Checking -> "引用を照合中…\n$issue"
    ResearchProgress.Saving -> "調査レポートを保存中…"
}
