package io.github.ninbyo02.lami.ui.text

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.util.LruCache
import android.view.View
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.ninbyo02.lami.math.LatexMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.math.ceil

@Composable
internal fun LatexMarkdownText(
    text: String,
    formulas: List<LatexMath>,
    style: TextStyle,
    fallback: @Composable () -> Unit,
) {
    val source = remember(text, formulas) { LatexSource(text, formulas) }
    var markdown by remember(source) { mutableStateOf(latexMarkdownCache.get(source)) }
    LaunchedEffect(source) {
        if (markdown == null) {
            markdown = withContext(Dispatchers.Default) {
                latexMarkdownCache.get(source) ?: renderLatexMarkdown(text, formulas).also {
                    latexMarkdownCache.put(source, it)
                }
            }
        }
    }
    val palette = MaterialTheme.colorScheme
    val fontSize = (style.fontSize.value.takeIf(Float::isFinite) ?: 14f) * LocalDensity.current.fontScale
    val content = markdown?.let { LatexPage(it, palette.onSurface.toArgb(), palette.primary.toArgb(), fontSize) }
    var height by remember(source, content) { mutableIntStateOf(0) }
    var failed by remember(text) { mutableStateOf(false) }
    Box {
        if (height == 0 || failed) fallback()
        if (!failed) {
            AndroidView(
                factory = ::LatexWebView,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(height.coerceAtLeast(1).dp)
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
                onRelease = LatexWebView::release,
            )
        }
    }
}

private data class LatexSource(val text: String, val formulas: List<LatexMath>)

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

private class LatexWebView(context: Context) : WebView(context) {
    var onHeight: ((Int) -> Unit)? = null
    var onFailure: (() -> Unit)? = null
    private var page = 0
    private var shellReady = false
    private var unavailable = false
    private var content: LatexPage? = null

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
                return localAsset(url.path.orEmpty().removePrefix("/"))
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

    fun show(next: LatexPage?) {
        if (unavailable) {
            onFailure?.invoke()
            return
        }
        if (content == next) return
        content = next
        page++
        if (shellReady && next != null) render(next)
    }

    fun reset() {
        onHeight = null
        onFailure = null
        content = null
        page++
        scrollTo(0, 0)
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

    private fun localAsset(name: String): WebResourceResponse {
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
            WebResourceResponse(mime, encoding, ByteArrayInputStream(bytes))
        } catch (_: IOException) {
            missingAsset()
        }
    }

    private inner class HeightReporter {
        @JavascriptInterface
        fun ready() {
            post {
                if (!unavailable) {
                    shellReady = true
                    content?.let(::render)
                }
            }
        }

        @JavascriptInterface
        fun resize(document: Int, height: Double) {
            if (!height.isFinite()) return
            post {
                if (!unavailable && page == document) onHeight?.invoke(ceil(height).toInt().coerceIn(1, 12_000))
            }
        }
    }
}

private fun missingAsset() = WebResourceResponse(
    "text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)),
)

private fun Int.cssColor() = "#" + (this and 0xFFFFFF).toString(16).padStart(6, '0')
