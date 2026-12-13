package io.github.ninbyo02.lami.ui.text

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.ninbyo02.lami.math.LatexMath
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil

@Composable
internal fun LatexMarkdownText(
    text: String,
    formulas: List<LatexMath>,
    style: TextStyle,
    fallback: @Composable () -> Unit,
) {
    val markdown = remember(text, formulas) { renderLatexMarkdown(text, formulas) }
    val palette = MaterialTheme.colorScheme
    val fontSize = (style.fontSize.value.takeIf(Float::isFinite) ?: 14f) * LocalDensity.current.fontScale
    val content = LatexPage(markdown, palette.onSurface.toArgb(), palette.primary.toArgb(), fontSize)
    var height by remember { mutableIntStateOf(24) }
    var failed by remember(text) { mutableStateOf(false) }
    if (failed) {
        fallback()
    } else {
        AndroidView(
            factory = ::LatexWebView,
            modifier = Modifier.fillMaxWidth().height(height.dp).testTag("chat_latex"),
            update = { view ->
                view.onHeight = { height = it }
                view.onFailure = { failed = true }
                view.show(content)
            },
            onRelease = LatexWebView::release,
        )
    }
}

private data class LatexPage(val markdown: String, val color: Int, val link: Int, val fontSize: Float) {
    fun html(page: Int): String = """
        <!doctype html>
        <html>
        <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; font-src 'self'; base-uri 'none'; form-action 'none'">
            <link rel="stylesheet" href="/katex/katex.min.css">
            <link rel="stylesheet" href="/chat.css">
            <script defer src="/katex/katex.min.js"></script>
            <script defer src="/render.js"></script>
        </head>
        <body style="font-size:${fontSize}px;color:${color.cssColor()};--link:${link.cssColor()}">
            <main id="lami-message" data-page="$page">$markdown</main>
        </body>
        </html>
    """.trimIndent()
}

private const val MATH_HOST = "lami-math.invalid"
private const val BRIDGE = "LamiMath"
private val nextViewId = AtomicInteger()
private val mathFont = Regex("""katex/fonts/KaTeX_[A-Za-z0-9-]+\.woff2""")

private class LatexWebView(context: Context) : WebView(context) {
    var onHeight: ((Int) -> Unit)? = null
    var onFailure: (() -> Unit)? = null
    private val viewId = nextViewId.incrementAndGet()
    private var page = 0
    private var content: LatexPage? = null
    @Volatile private var document: Pair<String, ByteArray>? = null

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
                if (request.isForMainFrame) {
                    val (path, html) = document ?: return missingAsset()
                    return if (url.path == path) {
                        WebResourceResponse(
                            "text/html", "UTF-8", 200, "OK",
                            mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(html),
                        )
                    } else {
                        missingAsset()
                    }
                }
                return localAsset(url.path.orEmpty().removePrefix("/"))
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (isCurrentDocument(request)) return false
                val url = request.url
                if (request.isForMainFrame && request.hasGesture() && url.host != MATH_HOST &&
                    (url.scheme == "https" || url.scheme == "http")
                ) {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url)) }
                }
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (isCurrentDocument(request)) onFailure?.invoke()
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, error: WebResourceResponse) {
                if (isCurrentDocument(request)) onFailure?.invoke()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                onFailure?.invoke()
                return true
            }
        }
    }

    fun show(next: LatexPage) {
        if (content == next) return
        content = next
        page++
        val path = "/message/$viewId/$page.html"
        document = path to next.html(page).toByteArray(Charsets.UTF_8)
        loadUrl("https://$MATH_HOST$path")
    }

    fun release() {
        onHeight = null
        onFailure = null
        document = null
        removeJavascriptInterface(BRIDGE)
        destroy()
    }

    private fun isCurrentDocument(request: WebResourceRequest): Boolean =
        request.isForMainFrame && request.url.scheme == "https" &&
            request.url.host == MATH_HOST && request.url.path == document?.first

    private fun localAsset(name: String): WebResourceResponse {
        val mime = when {
            name == "render.js" || name == "katex/katex.min.js" -> "text/javascript"
            name == "chat.css" || name == "katex/katex.min.css" -> "text/css"
            mathFont.matches(name) -> "font/woff2"
            else -> return missingAsset()
        }
        return try {
            val encoding = if (mime.startsWith("text/")) "UTF-8" else null
            WebResourceResponse(mime, encoding, context.assets.open("chat_math/$name"))
        } catch (_: IOException) {
            missingAsset()
        }
    }

    private inner class HeightReporter {
        @JavascriptInterface
        fun resize(document: Int, height: Double) {
            if (!height.isFinite()) return
            post {
                if (page == document) onHeight?.invoke(ceil(height).toInt().coerceIn(1, 12_000))
            }
        }
    }
}

private fun missingAsset() = WebResourceResponse(
    "text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)),
)

private fun Int.cssColor() = "#" + (this and 0xFFFFFF).toString(16).padStart(6, '0')
