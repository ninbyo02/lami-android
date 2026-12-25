package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.web.WebSearchSnapshot
import io.github.ninbyo02.lami.skills.web.WEB_SEARCH_MAX_RESULTS
import io.github.ninbyo02.lami.skills.web.publicWebSearchUrl
import io.github.ninbyo02.lami.skills.web.duckDuckGoSearchUrl
import io.github.ninbyo02.lami.skills.web.parseDuckDuckGoSnapshot

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.json.JSONTokener

@Composable
internal fun WebSearchPanel(state: WebSearchConversation, bindings: WebSearchHomeBindings? = null) {
    WebSearchPanel(state, bindings, state::cancel)
}

@Composable
internal fun WebSearchPanel(
    state: WebSearchConversation,
    bindings: WebSearchHomeBindings?,
    onCancel: () -> Unit = state::cancel,
) {
    val context = LocalContext.current
    val pending = state.pending
    val failure = state.failure
    if (pending == null && failure == null && state.planningOwner == null) return
    Column(Modifier.fillMaxWidth().testTag("web-search-panel").padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = when (pending?.stage) {
                    WebSearchStage.AWAITING_APPROVAL -> "この検索語を DuckDuckGo に送信しますか？"
                    WebSearchStage.SEARCHING -> "DuckDuckGoで検索中…"
                    WebSearchStage.CONFIRMING -> "DuckDuckGoの画面で確認操作をお願いします。"
                    WebSearchStage.READING -> "検索したページの本文を確認中…"
                    null -> failure?.message ?: "検索語を整理中…"
                },
                modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = onCancel, modifier = Modifier.testTag("web-search-cancel")) { Text("中止") }
        }
        if (pending != null) Text("検索語　${pending.request.query}", style = MaterialTheme.typography.bodySmall)
        if (pending?.stage == WebSearchStage.AWAITING_APPROVAL) {
            TextButton(onClick = { state.approve(pending.id) }, modifier = Modifier.testTag("web-search-approve")) { Text("送信して検索") }
        }
        if (pending?.canBrowse == true) {
            if (bindings == null) {
                DuckDuckGoSearchView(
                    turn = pending,
                    onResults = { state.obtained(pending.id, it) },
                    onConfirmation = { state.confirm(pending.id) },
                    onFailure = { state.failed(pending.id, it) },
                    onReleased = { state.searchViewReleased(pending.id) },
                    modifier = Modifier.fillMaxWidth().height(if (pending.stage == WebSearchStage.CONFIRMING) 320.dp else 120.dp),
                )
            } else {
                DisposableEffect(pending.id) { onDispose { state.searchViewReleased(pending.id) } }
                LaunchedEffect(pending.id) {
                    try { state.obtained(pending.id, bindings.search(pending.request)) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { state.failed(pending.id, "検索結果を取得できませんでした。入力内容は残しています。") }
                }
            }
        }
        if (failure != null && failure.query.isNotBlank()) {
            TextButton(onClick = {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(duckDuckGoSearchUrl(failure.query)))) }
            }) { Text("DuckDuckGoを開く") }
        }
    }
}

/** Only the genuine WebView identity is used; the app never clicks or solves a confirmation challenge. */
@Composable
internal fun DuckDuckGoSearchView(
    turn: PendingWebSearch,
    onResults: (WebSearchSnapshot) -> Unit,
    onConfirmation: () -> Unit,
    onFailure: (String) -> Unit,
    onReleased: () -> Unit,
    modifier: Modifier = Modifier,
) {
    key(turn.id, turn.owner) {
        DuckDuckGoSearchView(
            query = turn.request.query, onResults = onResults, onConfirmation = onConfirmation,
            onFailure = onFailure, onReleased = onReleased, modifier = modifier,
        )
    }
}

@Composable
internal fun DuckDuckGoSearchView(
    query: String,
    onResults: (WebSearchSnapshot) -> Unit,
    onConfirmation: () -> Unit,
    onFailure: (String) -> Unit,
    onReleased: () -> Unit,
    modifier: Modifier = Modifier,
    maxResults: Int = WEB_SEARCH_MAX_RESULTS,
    acceptEmpty: Boolean = false,
    privateQuery: Boolean = false,
) {
    val results = rememberUpdatedState(onResults)
    val confirmation = rememberUpdatedState(onConfirmation)
    val failure = rememberUpdatedState(onFailure)
    val released = rememberUpdatedState(onReleased)
    val session = remember(query, maxResults, acceptEmpty, privateQuery) {
        DuckDuckGoViewSession(query, maxResults, acceptEmpty, privateQuery,
            { results.value(it) }, { confirmation.value() }, { failure.value(it) })
    }
    AndroidView(
        factory = { context -> session.create(context) },
        modifier = modifier.testTag("duckduckgo-search-view"),
        onReset = null,
        onRelease = { view -> session.close(view); released.value() },
        update = {},
    )
}

private class DuckDuckGoViewSession(
    private val query: String,
    private val maxResults: Int,
    private val acceptEmpty: Boolean,
    private val privateQuery: Boolean,
    private val onResults: (WebSearchSnapshot) -> Unit,
    private val onConfirmation: () -> Unit,
    private val onFailure: (String) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var ended = false
    private var awaitingHuman = false
    private var start = 0L
    private var confirmationStart = 0L

    fun create(context: android.content.Context): WebView = WebView(context).also { view ->
        web = view
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = !privateQuery
            if (privateQuery) cacheMode = WebSettings.LOAD_NO_CACHE
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            mediaPlaybackRequiresUserGesture = true
        }
        view.webChromeClient = WebChromeClient()
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host.orEmpty().lowercase()
                val allowed = request.url.scheme == "https" && (host == "duckduckgo.com" || host.endsWith(".duckduckgo.com"))
                if (!privateQuery && !allowed && request.hasGesture() && publicWebSearchUrl(request.url.toString()) != null) {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                }
                return !allowed
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) fail("検索に接続できませんでした。通信状態を確認して、もう一度送信してください。")
            }
            override fun onReceivedSslError(view: WebView, ssl: SslErrorHandler, error: SslError) {
                ssl.cancel()
                fail("安全な接続を確認できず、検索を中止しました。")
            }
        }
        start = SystemClock.elapsedRealtime()
        val url = duckDuckGoSearchUrl(query)
        if (privateQuery) view.loadUrl(url, mapOf("Cache-Control" to "no-store")) else view.loadUrl(url)
        handler.postDelayed(::sample, 250)
    }

    private fun sample() {
        val view = web?.takeUnless { ended } ?: return
        view.evaluateJavascript(DUCKDUCKGO_RESULT_SNAPSHOT) { wrapped ->
            if (ended) return@evaluateJavascript
            val json = runCatching { JSONTokener(wrapped).nextValue() as? String }.getOrNull()
            val root = json?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (root?.optBoolean("challenge") == true && !awaitingHuman) {
                awaitingHuman = true
                confirmationStart = SystemClock.elapsedRealtime()
                onConfirmation()
            }
            if (root != null && !root.optBoolean("challenge")) {
                parseDuckDuckGoSnapshot(query, root.toString(), maxResults, acceptEmpty)?.let { snapshot ->
                    ended = true
                    handler.removeCallbacksAndMessages(null)
                    view.stopLoading()
                    onResults(snapshot)
                    return@evaluateJavascript
                }
            }
            val now = SystemClock.elapsedRealtime()
            if ((awaitingHuman && now - confirmationStart > 90_000) || (!awaitingHuman && now - start > 15_000)) {
                fail(if (awaitingHuman) "確認待ちを終了しました。検索内容は入力欄に残しています。" else "検索結果の取得に時間がかかっています。入力内容を確認して、もう一度送信してください。")
            } else handler.postDelayed(::sample, if (awaitingHuman) 1000 else 500)
        }
    }

    private fun fail(message: String) {
        if (ended) return
        ended = true
        handler.removeCallbacksAndMessages(null)
        web?.stopLoading()
        onFailure(message)
    }

    fun close(view: WebView) {
        ended = true
        handler.removeCallbacksAndMessages(null)
        view.stopLoading()
        if (privateQuery) view.clearHistory()
        view.destroy()
        web = null
    }
}

/** No page HTML is executed in the model or native app. This fixed script only reads rendered search data. */
internal const val DUCKDUCKGO_RESULT_SNAPSHOT = """
(function(){
  var t=document.body?document.body.innerText:'';
  var challenge=/bots use DuckDuckGo|made by a human|complete the following challenge|unfortunately[^\n]*bots/i.test(t)||!!document.querySelector('#challenge-form,form[action*="anomaly.js"]');
  var nodes=document.querySelectorAll('a[data-testid="result-title-a"],a.result__a,a.result-link,article[data-testid="result"] h2 a');
  var rows=[],seen={};
  Array.prototype.forEach.call(nodes,function(a){try{
    if(a.closest('.result--ad,[data-testid="ad"],[data-testid="ad-result"]'))return;
    var u=new URL(a.href,location.href);if(u.searchParams.has('uddg'))u=new URL(u.searchParams.get('uddg'));
    if(!/^https:$/.test(u.protocol)||/(^|\.)duckduckgo\.com$/.test(u.hostname)||u.hostname==='duck.ai'||seen[u.href])return;
    var title=(a.innerText||a.textContent||'').trim();if(!title)return;seen[u.href]=true;
    var card=a.closest('article,.result,.web-result');
    rows.push({title:title.substring(0,320),url:u.href.substring(0,2048),snippet:card?(card.innerText||'').substring(0,1600):''});
  }catch(e){}});
  var noResults=!!document.querySelector('[data-testid="no-results"],.no-results,.result--no-result');
  return JSON.stringify({challenge:challenge,noResults:noResults,results:rows.slice(0,8)});
})()
"""
