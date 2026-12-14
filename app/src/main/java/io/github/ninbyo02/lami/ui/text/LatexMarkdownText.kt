package io.github.ninbyo02.lami.ui.text

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.doOnDetach
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.math.LatexMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil

private val latexProvider = lazy { runCatching { WebView.getWebViewClassLoader() } }

@Composable
internal fun PrepareLatexRenderer() {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(context, owner) {
        if (preparedLatexViews[owner]?.view == null) {
            // Load the provider off the UI thread while the streamed text remains visible.
            withContext(Dispatchers.IO) { latexProvider.value }
            withFrameNanos { }
        }
        if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@LaunchedEffect
        val slot = latexViewSlot(owner)
        val view = slot.view ?: LatexWebView(context).also { slot.view = it }
        view.warmFonts()
    }
}

// The streaming row can leave the composition before the persisted answer takes its place.
// Keep one spare renderer with the screen's lifecycle so either row can claim it.
private val preparedLatexViews = mutableMapOf<LifecycleOwner, PreparedLatexView>()

private fun latexViewSlot(owner: LifecycleOwner): PreparedLatexView =
    preparedLatexViews.getOrPut(owner) { PreparedLatexView().also(owner.lifecycle::addObserver) }

private fun recycleLatexView(owner: LifecycleOwner, view: LatexWebView) {
    if (!view.park()) {
        view.release()
        return
    }
    view.doOnDetach {
        view.context.mainExecutor.execute {
            if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                preparedLatexViews[owner]?.view != null || !view.isUsable
            ) {
                view.release()
            } else {
                // AndroidView has released its holder, but the detached child can still have a parent.
                (view.parent as? ViewGroup)?.removeView(view)
                latexViewSlot(owner).view = view
            }
        }
    }
}

private class PreparedLatexView : DefaultLifecycleObserver {
    var view: LatexWebView? = null

    fun take(context: Context): LatexWebView? {
        val prepared = view ?: return null
        view = null
        if (prepared.context === context && prepared.isUsable) return prepared
        prepared.release()
        return null
    }

    override fun onStop(owner: LifecycleOwner) {
        view?.release()
        view = null
    }

    override fun onDestroy(owner: LifecycleOwner) {
        onStop(owner)
        preparedLatexViews.remove(owner)
    }
}

@Composable
internal fun LatexMarkdownText(
    text: String,
    formulas: List<LatexMath>,
    style: TextStyle,
    isStreaming: Boolean,
    notes: Map<String, List<LatexMathNote>>,
    streamingNotes: ((String, List<LatexMath>) -> Map<String, List<LatexMathNote>>)? = null,
    fallback: @Composable (List<LatexMathNote>) -> Unit,
) {
    val owner = LocalLifecycleOwner.current
    var providerReady by remember { mutableStateOf(latexProvider.isInitialized()) }
    LaunchedEffect(Unit) {
        if (!providerReady) {
            withContext(Dispatchers.IO) { latexProvider.value }
            providerReady = true
        }
    }
    val source = remember(text, formulas, notes) { LatexSource(text, formulas, notes) }
    val latestSource by rememberUpdatedState(source)
    val latestStreamingNotes by rememberUpdatedState(streamingNotes)
    var rendered by remember {
        mutableStateOf(
            if (isStreaming) null else latexMarkdownCache.get(source)?.let { RenderedLatex(it, source, source.notes) },
        )
    }
    LaunchedEffect(isStreaming, source.takeUnless { isStreaming }) {
        if (isStreaming) {
            // Keep the current page visible while batching bursts of new tokens.
            snapshotFlow { latestSource to latestStreamingNotes }.conflate().collect { (next, notesForStream) ->
                rendered = withContext(Dispatchers.Default) {
                    val pageNotes = notesForStream?.invoke(next.text, next.formulas) ?: next.notes
                    RenderedLatex(renderLatexMarkdown(next.text, next.formulas, pageNotes), next, pageNotes)
                }
                delay(100)
            }
        } else {
            rendered = withContext(Dispatchers.Default) {
                val html = latexMarkdownCache.get(source) ?: renderLatexMarkdown(source.text, source.formulas, source.notes).also { html ->
                    latexMarkdownCache.put(source, html)
                }
                RenderedLatex(html, source, source.notes)
            }
        }
    }
    val palette = MaterialTheme.colorScheme
    val fontSize = (style.fontSize.value.takeIf(Float::isFinite) ?: 14f) * LocalDensity.current.fontScale
    val content = rendered?.let { LatexPage(it.markdown, palette.onSurface.toArgb(), palette.primary.toArgb(), fontSize) }
    var height by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    var mounted by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        if (height == 0 || failed) {
            val fallbackNotes = if (failed) {
                rendered?.takeIf { it.source == source }?.notes?.values?.flatten() ?: notes.values.flatten()
            } else {
                emptyList()
            }
            fallback(fallbackNotes)
        }
        if (!failed && providerReady && (mounted || content != null || preparedLatexViews[owner]?.view != null)) {
            SideEffect { mounted = true }
            val viewport = if (height == 0) Modifier.matchParentSize() else Modifier.fillMaxWidth().height(height.dp)
            AndroidView(
                factory = { context -> preparedLatexViews[owner]?.take(context) ?: LatexWebView(context, content) },
                modifier = viewport
                    .alpha(if (height == 0) 0f else 1f)
                    .testTag("chat_latex"),
                update = { view ->
                    view.importantForAccessibility = if (height == 0) {
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    } else {
                        View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                    }
                    view.onHeight = { height = it }
                    view.onFailure = { failed = true }
                    view.show(content)
                },
                onReset = LatexWebView::reset,
                onRelease = { view -> recycleLatexView(owner, view) },
            )
        }
    }
}

private data class LatexSource(
    val text: String,
    val formulas: List<LatexMath>,
    val notes: Map<String, List<LatexMathNote>>,
)

private data class RenderedLatex(
    val markdown: String,
    val source: LatexSource,
    val notes: Map<String, List<LatexMathNote>>,
)

private val latexMarkdownCache = object : LruCache<LatexSource, String>(512 * 1024) {
    override fun sizeOf(key: LatexSource, value: String): Int =
        (key.text.length + key.formulas.sumOf { it.tex.length } + value.length) * 2
}

private data class LatexPage(val markdown: String, val color: Int, val link: Int, val fontSize: Float)

private const val MATH_HOST = "lami-math.invalid"
private const val MATH_PATH = "/index.html"
private const val MATH_URL = "https://$MATH_HOST$MATH_PATH"
private const val BRIDGE = "LamiMath"
private val mathFont = Regex("""katex/fonts/KaTeX_[A-Za-z0-9-]+\.woff2""")
private val latexAssetCache = object : LruCache<String, ByteArray>(768 * 1024) {
    override fun sizeOf(key: String, value: ByteArray): Int = value.size
}

private class LatexWebView(context: Context, firstPage: LatexPage? = null) : WebView(context) {
    var onHeight: ((Int) -> Unit)? = null
    var onFailure: (() -> Unit)? = null
    val isUsable: Boolean get() = !unavailable
    private var page = if (firstPage == null) 0 else 1
    private var shellReady = false
    private var unavailable = false
    private var content = firstPage
    private val initialDocument = AtomicReference(firstPage)
    private var hasMeasuredPage = false
    private var parked = false
    private var warmFontsWhenReady = false

    init {
        tag = "chat_latex_webview"
        setBackgroundColor(Color.TRANSPARENT)
        isVerticalScrollBarEnabled = false
        settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            textZoom = 100
            useWideViewPort = true
        }
        addJavascriptInterface(HeightReporter(), BRIDGE)
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val url = request.url
                if (url.scheme != "https" || url.host != MATH_HOST) return missingAsset()
                if (request.isForMainFrame && url.path != MATH_PATH) return missingAsset()
                val firstContent = if (request.isForMainFrame) initialDocument.getAndSet(null) else null
                return localAsset(url.path.orEmpty().removePrefix("/"), firstContent)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (request.isForMainFrame && request.hasGesture() && url.host != MATH_HOST &&
                    (url.scheme == "https" || url.scheme == "http")
                ) {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url)) }
                }
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) fail()
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, error: WebResourceResponse) {
                if (request.isForMainFrame) fail()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                fail()
                return true
            }
        }
        loadUrl(MATH_URL)
    }

    fun warmFonts() {
        if (unavailable) return
        if (shellReady) {
            evaluateJavascript("window.warmLamiMathFonts()", null)
        } else {
            warmFontsWhenReady = true
        }
    }

    fun show(next: LatexPage?) {
        if (unavailable) {
            onFailure?.invoke()
            return
        }
        if (content == next) {
            if (parked && next != null) {
                parked = false
                evaluateJavascript("window.resumeLamiMath($page)", null)
            }
            return
        }
        if (next == null && parked) return
        parked = false
        hasMeasuredPage = false
        content = next
        page++
        if (shellReady && next != null) render(next)
    }

    fun reset() {
        onHeight = null
        onFailure = null
        content = null
        parked = false
        hasMeasuredPage = false
        page++
        scrollTo(0, 0)
    }

    fun park(): Boolean {
        if (unavailable || !shellReady || !hasMeasuredPage || content == null) return false
        onHeight = null
        onFailure = null
        parked = true
        page++
        scrollTo(0, 0)
        return true
    }

    fun release() {
        reset()
        unavailable = true
        removeJavascriptInterface(BRIDGE)
        destroy()
    }

    private fun render(content: LatexPage) {
        val payload = JSONArray()
            .put(page)
            .put(content.markdown)
            .put(content.color.cssColor())
            .put(content.link.cssColor())
            .put(content.fontSize.toDouble())
        evaluateJavascript("window.renderLamiMath($payload)", null)
    }

    private fun fail() {
        unavailable = true
        onFailure?.invoke()
    }

    private fun localAsset(name: String, firstContent: LatexPage?): WebResourceResponse {
        val mime = when {
            name == "index.html" -> "text/html"
            name == "render.js" || name == "katex/katex.min.js" -> "text/javascript"
            name == "chat.css" || name == "katex/katex.min.css" -> "text/css"
            mathFont.matches(name) -> "font/woff2"
            else -> return missingAsset()
        }
        return try {
            val encoding = if (mime.startsWith("text/")) "UTF-8" else null
            val bytes = latexAssetCache.get(name) ?: context.assets.open("chat_math/$name").use { it.readBytes() }
                .also { latexAssetCache.put(name, it) }
            val body = if (firstContent == null) bytes else {
                val initial = """<template id="lami-first-page" data-color="${firstContent.color.cssColor()}" data-link="${firstContent.link.cssColor()}" data-size="${firstContent.fontSize}">${firstContent.markdown}</template>"""
                bytes.toString(Charsets.UTF_8).replace("<!-- lami-first-page -->", initial).toByteArray(Charsets.UTF_8)
            }
            WebResourceResponse(mime, encoding, ByteArrayInputStream(body))
        } catch (_: IOException) {
            missingAsset()
        }
    }

    private inner class HeightReporter {
        @JavascriptInterface
        fun ready(rendered: Int) {
            context.mainExecutor.execute {
                if (!unavailable) {
                    shellReady = true
                    if (warmFontsWhenReady) {
                        warmFontsWhenReady = false
                        warmFonts()
                    }
                    val next = content
                    if (next != null && page != rendered) render(next)
                }
            }
        }

        @JavascriptInterface
        fun resize(document: Int, height: Double) {
            if (!height.isFinite()) return
            post {
                if (!unavailable && page == document) {
                    hasMeasuredPage = true
                    onHeight?.invoke(ceil(height).toInt().coerceIn(1, 12_000))
                }
            }
        }
    }
}

private fun missingAsset() = WebResourceResponse(
    "text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)),
)

private fun Int.cssColor() = "#" + (this and 0xFFFFFF).toString(16).padStart(6, '0')
