package io.github.ninbyo02.lami.spaces

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import io.github.ninbyo02.lami.BuildConfig
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup

private const val COMPILER_ORIGIN = "https://lami-space-compiler.invalid"
private const val CODE_MODE_COMPILER_ORIGIN = "https://lami-code-mode-compiler.invalid"
private const val CODE_MODE_SANDBOX_ORIGIN = "https://lami-code-mode-sandbox-compiler.invalid"
private const val COMPILER_POLICY =
    "default-src 'none'; script-src 'self'; connect-src 'self'; worker-src 'self'; base-uri 'none'; frame-ancestors 'none'"
private const val PLAYER_POLICY =
    "default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; img-src 'self' data:; media-src data:; " +
        "base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
private const val RUNTIME_ERRORS_PATH = "/runtime-errors.js"
private const val CALENDAR_VIEW_PATH = "/calendar-view.js"
private const val WIDGETS_PATH = "/space-widgets.js"
internal const val SPACE_CLOCK_SLOT = "data-lami-clock"
internal const val SPACE_WEATHER_SLOT = "data-lami-weather"

internal suspend fun compileSpaceTypeScript(context: Context, source: String): String {
    val payload = compileWithTimeout(context, source, COMPILER_ORIGIN)
    return payload.optString("javaScript").takeIf { it.isNotBlank() }
        ?: throw SpaceException("型検査の結果を取得できませんでした。")
}

// CM-01: only the declarative capability identifiers leave the compiler; never generated JavaScript.
internal suspend fun compileCodeModeTypeScript(context: Context, source: String): List<String> {
    check(BuildConfig.DEBUG) { "Code Mode is available only in debug builds." }
    require(source.length in 1..4096)
    val payload = compileWithTimeout(context, source, CODE_MODE_COMPILER_ORIGIN)
    val ids = payload.optJSONArray("capabilityIds")
        ?: throw SpaceException("Code Modeのプランを取得できませんでした。")
    if (payload.has("javaScript") || ids.length() !in 1..3) {
        throw SpaceException("Code Modeのプラン形式が不正です。")
    }
    return (0 until ids.length()).map { index ->
        ids.opt(index) as? String ?: throw SpaceException("Code Modeの操作IDが不正です。")
    }
}

// CM-02 only receives bounded inert instructions, not executable JavaScript.
internal suspend fun compileSandboxCodeModeTypeScript(context: Context, source: String): List<String> {
    check(BuildConfig.DEBUG)
    require(source.length in 1..4096)
    val payload = compileWithTimeout(context, source, CODE_MODE_SANDBOX_ORIGIN)
    val instructions = payload.optJSONArray("instructions")
        ?: throw SpaceException("隔離プランの命令列がありません。")
    if (payload.has("javaScript") || payload.has("capabilityIds") || instructions.length() !in 1..96) {
        throw SpaceException("隔離プランの形式が不正です。")
    }
    return (0 until instructions.length()).map { index ->
        val instruction = instructions.opt(index) as? String
            ?: throw SpaceException("隔離プランの命令形式が不正です。")
        if (instruction.length !in 1..16) throw SpaceException("隔離プランの命令が長すぎます。")
        instruction
    }
}

private suspend fun compileWithTimeout(context: Context, source: String, origin: String): JSONObject =
    withContext(Dispatchers.Main.immediate) {
        withTimeoutOrNull(30_000) { compileLocally(context, source, origin) }
            ?: throw SpaceException("端末内での型検査が時間内に終わりませんでした。")
    }

private suspend fun compileLocally(context: Context, source: String, origin: String): JSONObject {
    val result = CompletableDeferred<JSONObject>()
    val compilerUrl = "$origin/index.html"
    val webView = WebView(context).apply { configureForLocalSpace() }
    var port: WebMessagePort? = null
    fun fail(message: String) {
        result.completeExceptionally(SpaceException(message))
    }
    webView.webViewClient = object : LocalSpaceClient(Uri.parse(origin)) {
        override fun localResponse(path: String): WebResourceResponse? {
            // The Android asset packager unpacks files named *.gz when it builds the APK.
            val asset = when (path) {
                "/index.html" -> "compiler.html" to "text/html"
                "/compiler.js" -> "compiler.js" to "text/javascript"
                "/checker.js" -> return localResponse("text/javascript", compilerWorker(context), COMPILER_POLICY)
                "/types.json" -> "types.json.gzip" to "application/json"
                else -> return null
            }
            val input = context.assets.open("spaces/" + asset.first)
            val body = if (asset.first.endsWith(".gzip")) openGzip(input) else input
            return localResponse(asset.second, body, COMPILER_POLICY)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (url != compilerUrl || port != null || result.isCompleted) return
            try {
                val channel = view.createWebMessageChannel()
                port = channel[0]
                channel[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(port: WebMessagePort, message: WebMessage) {
                        try {
                            val payload = JSONObject(message.data.orEmpty())
                            if (payload.has("error")) {
                                fail(payload.optString("error").ifBlank { "型検査の結果を取得できませんでした。" })
                            } else {
                                result.complete(payload)
                            }
                        } catch (_: Exception) {
                            fail("型検査の結果を読み込めませんでした。")
                        }
                    }
                })
                view.postWebMessage(WebMessage(source, arrayOf(channel[1])), Uri.parse(origin))
            } catch (_: RuntimeException) {
                fail("型検査を開始できませんでした。")
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) fail("端末内の型検査を開けませんでした。")
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            fail("型検査が中断されました。")
            return true
        }
    }
    try {
        webView.loadUrl(compilerUrl)
        return result.await()
    } finally {
        port?.close()
        webView.destroy()
    }
}

private fun compilerWorker(context: Context): InputStream {
    // Some WebViews intercept the worker script but bypass interception for importScripts().
    val compiler = openGzip(context.assets.open("spaces/typescript.js.gzip"))
    return try {
        val checker = context.assets.open("spaces/checker.js")
        SequenceInputStream(compiler, SequenceInputStream("\n".byteInputStream(), checker))
    } catch (failure: IOException) {
        compiler.close()
        throw failure
    }
}

private fun openGzip(input: InputStream): GZIPInputStream = try {
    GZIPInputStream(input)
} catch (failure: IOException) {
    input.close()
    throw failure
}

private fun spaceOrigin(id: String): Uri {
    require(isSpaceId(id))
    return Uri.parse("https://space-$id.lami-spaces.invalid")
}

internal fun createSpacePlayer(
    context: Context,
    space: SavedSpace,
    onFailure: () -> Unit,
    onRuntimeError: (SpaceRuntimeError) -> Unit,
    calendarConnected: Boolean = false,
): SpacePlayerView {
    val origin = spaceOrigin(space.version.id)
    val indexUrl = "$origin/index.html"
    val imagesByPath = space.images.associateBy(SpaceImage::urlPath)
    val options = SpaceContentOptions.fromPage(space.page)
    val calendarEnabled = calendarConnected && options.calendar
    val player = SpacePlayerView(context, origin, calendarEnabled, options.weather)
    return player.apply {
        // WebView treats WRAP_CONTENT as an intrinsic-height document, even inside a measured Compose AndroidView.
        // A full-viewport space needs a definite containing block for percentage heights and viewport units.
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        configureForLocalSpace()
        settings.domStorageEnabled = true
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (message.sourceId() == origin.toString() + RUNTIME_ERRORS_PATH) {
                    SpaceRuntimeError.fromConsole(message.message())?.let(onRuntimeError)
                }
                return true
            }
        }
        webViewClient = object : LocalSpaceClient(origin) {
            override fun localResponse(path: String): WebResourceResponse? = when (path) {
                "/index.html" -> {
                    // Install the listener before the saved module runs, including pages saved by older versions.
                    val page = Jsoup.parse(space.page).apply {
                        head().prependElement("script").attr("src", RUNTIME_ERRORS_PATH)
                        if (calendarEnabled) {
                            head().appendElement("script").attr("src", CALENDAR_VIEW_PATH).attr("defer", "")
                        }
                        if (selectFirst("[$SPACE_CLOCK_SLOT], [$SPACE_WEATHER_SLOT]") != null) {
                            head().appendElement("script").attr("src", WIDGETS_PATH).attr("defer", "")
                        }
                        outputSettings().prettyPrint(false)
                    }
                    localResponse("text/html", page.outerHtml().byteInputStream(), PLAYER_POLICY)
                }
                SPACE_SCRIPT_PATH -> localResponse("text/javascript", space.javaScript.byteInputStream(), PLAYER_POLICY)
                RUNTIME_ERRORS_PATH -> localResponse(
                    "text/javascript", context.assets.open("spaces/runtime-errors.js"), PLAYER_POLICY,
                )
                WIDGETS_PATH -> localResponse(
                    "text/javascript", context.assets.open("spaces/space-widgets.js"), PLAYER_POLICY,
                )
                CALENDAR_VIEW_PATH -> if (calendarEnabled) {
                    localResponse("text/javascript", context.assets.open("spaces/calendar-view.js"), PLAYER_POLICY)
                } else null
                else -> imagesByPath[path]?.let { localResponse(SPACE_IMAGE_MIME, it.file.inputStream(), PLAYER_POLICY) }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (url == indexUrl) player.localPageFinished()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) onFailure()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                onFailure()
                return true
            }
        }
        loadWhenSized(indexUrl)
    }
}

internal suspend fun clearSpacePlayerStorage(context: Context, id: String): Boolean =
    withContext(Dispatchers.Main.immediate) {
        val origin = spaceOrigin(id)
        val url = "$origin/index.html"
        val done = CompletableDeferred<Boolean>()
        val view = WebView(context).apply {
            configureForLocalSpace()
            settings.domStorageEnabled = true
            webViewClient = object : LocalSpaceClient(origin) {
                override fun localResponse(path: String): WebResourceResponse? =
                    if (path == "/index.html") {
                        localResponse("text/html", "<!doctype html><title></title>".byteInputStream(), PLAYER_POLICY)
                    } else null

                override fun onPageFinished(view: WebView, url: String?) {
                    if (url == "$origin/index.html" && !done.isCompleted) {
                        view.evaluateJavascript("localStorage.clear(); sessionStorage.clear(); true") {
                            done.complete(it == "true")
                        }
                    }
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    done.complete(false)
                    return true
                }
            }
        }
        try {
            view.loadUrl(url)
            withTimeoutOrNull(5_000) { done.await() } == true
        } finally {
            view.destroy()
        }
    }

internal class SpacePlayerView(
    context: Context,
    private val origin: Uri,
    private val calendarEnabled: Boolean,
    private val weatherEnabled: Boolean,
) : WebView(context) {
    private var calendarMessage: String? = null
    private var weatherMessage: String? = null
    private var pageFinished = false

    fun loadWhenSized(url: String) {
        if (width > 0 && height > 0) {
            loadUrl(url)
            return
        }
        addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                view: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
            ) {
                if (right <= left || bottom <= top) return
                removeOnLayoutChangeListener(this)
                loadUrl(url)
            }
        })
    }

    fun showCalendar(message: String?) {
        if (!calendarEnabled) return
        if (calendarMessage == message) return
        calendarMessage = message
        deliver(message)
    }

    fun showWeather(message: String?) {
        if (!weatherEnabled) return
        if (weatherMessage == message) return
        weatherMessage = message
        deliver(message)
    }

    fun localPageFinished() {
        pageFinished = true
        deliver(calendarMessage)
        deliver(weatherMessage)
    }

    private fun deliver(message: String?) {
        if (pageFinished && message != null) postWebMessage(WebMessage(message), origin)
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun WebView.configureForLocalSpace() {
    settings.javaScriptEnabled = true
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.blockNetworkLoads = true
}

private abstract class LocalSpaceClient(private val origin: Uri) : WebViewClient() {
    abstract fun localResponse(path: String): WebResourceResponse?

    final override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
        val url = request.url
        if (request.method != "GET" || url.scheme != origin.scheme || url.encodedAuthority != origin.encodedAuthority ||
            url.encodedQuery != null || (request.isForMainFrame && url.encodedPath != "/index.html")
        ) {
            return blocked()
        }
        return try {
            localResponse(url.encodedPath.orEmpty()) ?: blocked()
        } catch (_: IOException) {
            blocked()
        }
    }

    final override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
}

private fun localResponse(mime: String, body: InputStream, policy: String) = WebResourceResponse(
    mime, Charsets.UTF_8.name(), 200, "OK",
    mapOf("Content-Security-Policy" to policy, "Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff"),
    body,
)

private fun blocked() = WebResourceResponse(
    "text/plain", Charsets.UTF_8.name(), 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)),
)
