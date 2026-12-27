package io.github.ninbyo02.lami.skills.web

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

internal fun interface WebSearchPageReader {
    suspend fun read(hit: WebSearchHit, query: String): WebSearchSource
}

internal fun isPublicWebAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
        address.isSiteLocalAddress || address.isMulticastAddress) return false
    val b = address.address.map { it.toInt() and 255 }
    if (b.size == 4) {
        if (b[0] == 0 || b[0] == 10 || b[0] == 127 || b[0] >= 224) return false
        if (b[0] == 100 && b[1] in 64..127) return false
        if (b[0] == 169 && b[1] == 254) return false
        if (b[0] == 172 && b[1] in 16..31) return false
        if (b[0] == 192 && (b[1] == 168 || (b[1] == 0 && b[2] in 0..2))) return false
        if (b[0] == 198 && (b[1] in 18..19 || b[1] == 51 && b[2] == 100)) return false
        if (b[0] == 203 && b[1] == 0 && b[2] == 113) return false
        return true
    }
    if (b.size != 16 || (b[0] and 0xe0) != 0x20) return false // Global unicast only; excludes ULA and NAT64.
    if (b[0] == 0x20 && b[1] == 0x02) return false // 6to4 can embed a private IPv4 destination.
    if (b.take(4) == listOf(0x20, 0x01, 0, 0) || b.take(4) == listOf(0x20, 0x01, 0x0d, 0xb8)) return false
    return true
}

internal class PublicWebSearchDns(private val delegate: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> = delegate.lookup(hostname).also { addresses ->
        if (addresses.isEmpty() || addresses.any { !isPublicWebAddress(it) }) throw UnknownHostException("A public web address is required")
    }
}

internal data class WebResearchOriginal(val url: String, val lines: List<String>)

internal enum class WebResearchReadFailure {
    INVALID_URL, NETWORK, HTTP, MEDIA_TYPE, SIZE_LIMIT, EMPTY_TEXT
}

internal sealed interface WebResearchRead {
    data class Read(val original: WebResearchOriginal) : WebResearchRead
    data class Unavailable(val reason: WebResearchReadFailure, val httpStatus: Int? = null) : WebResearchRead
}

internal class WebSearchPageClient(
    dns: Dns = Dns.SYSTEM,
    builder: OkHttpClient.Builder = OkHttpClient.Builder(),
) : WebSearchPageReader {
    companion object {
        val shared by lazy { WebSearchPageClient() }
        private const val MAX_BODY_BYTES = 262_144L
        private const val RESEARCH_BODY_BYTES = 2_097_152L
    }

    private val client = builder
        // A proxy may resolve the destination without invoking PublicWebSearchDns.
        .proxy(Proxy.NO_PROXY)
        .dns(PublicWebSearchDns(dns))
        .callTimeout(4, TimeUnit.SECONDS)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    override suspend fun read(hit: WebSearchHit, query: String): WebSearchSource = withContext(Dispatchers.IO) {
        val page = fetchPage(hit.url, MAX_BODY_BYTES)
        val body = page.text ?: return@withContext WebSearchSource(hit, bodyStatus = WebSearchBodyStatus.UNAVAILABLE)
        val excerpt = extractWebPage(body, query, page.html)
            ?: return@withContext WebSearchSource(hit, bodyStatus = WebSearchBodyStatus.UNAVAILABLE)
        WebSearchSource(hit, excerpt.text, WebSearchBodyStatus.READ, excerpt.dates, page.url)
    }

    suspend fun readOriginal(url: String): WebResearchRead = withContext(Dispatchers.IO) {
        val response = fetchPage(url, RESEARCH_BODY_BYTES)
        val body = response.text ?: return@withContext WebResearchRead.Unavailable(
            response.failure ?: WebResearchReadFailure.HTTP, response.status,
        )
        val lines = webResearchPageLines(body, response.html)
        if (lines.isEmpty()) return@withContext WebResearchRead.Unavailable(WebResearchReadFailure.EMPTY_TEXT)
        WebResearchRead.Read(WebResearchOriginal(response.url, lines))
    }

    suspend fun readResearchIndex(url: HttpUrl): String? {
        val publicUrl = publicWebSearchUrl(url.toString()) ?: return null
        return get(publicUrl, MAX_BODY_BYTES, json = true).text
    }

    private data class Page(
        val url: String = "",
        val status: Int? = null,
        val location: String? = null,
        val text: String? = null,
        val html: Boolean = false,
        val failure: WebResearchReadFailure? = null,
    )

    private val redirectStatuses = setOf(301, 302, 303, 307, 308)

    private suspend fun fetchPage(rawUrl: String, maxBytes: Long): Page {
        var url = publicWebSearchUrl(rawUrl) ?: return Page(failure = WebResearchReadFailure.INVALID_URL)
        repeat(3) { redirectCount ->
            val response = get(url, maxBytes)
            if (response.status !in redirectStatuses || redirectCount == 2) return response
            url = response.location?.let(url::resolve)?.toString()?.let(::publicWebSearchUrl)
                ?: return Page(failure = WebResearchReadFailure.INVALID_URL)
        }
        error("Redirect loop exhausted")
    }

    private suspend fun get(url: HttpUrl, maxBytes: Long, json: Boolean = false): Page = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(Request.Builder().url(url)
            .header("User-Agent", "LAMI-Android-WebSearch/1.0")
            .header("Accept", if (json) "application/json" else "text/html,text/plain;q=0.8")
            .build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resume(Page(failure = WebResearchReadFailure.NETWORK))
            }
            override fun onResponse(call: Call, response: Response) {
                val page = try {
                    response.use {
                        val status = Page(url = url.toString(), status = it.code)
                        if (it.code in redirectStatuses) return@use status.copy(location = it.header("Location"))
                        if (it.code != 200) return@use status.copy(failure = WebResearchReadFailure.HTTP)
                        val body = it.body ?: return@use status.copy(failure = WebResearchReadFailure.EMPTY_TEXT)
                        val type = body.contentType()
                        val html = type?.type == "text" && type.subtype == "html"
                        val accepted = if (json) type?.type == "application" && type.subtype == "json"
                            else html || type?.type == "text" && type.subtype == "plain"
                        if (!accepted) return@use status.copy(failure = WebResearchReadFailure.MEDIA_TYPE)
                        if (body.contentLength() > maxBytes) return@use status.copy(failure = WebResearchReadFailure.SIZE_LIMIT)
                        val source = body.source()
                        if (source.request(maxBytes + 1)) return@use status.copy(failure = WebResearchReadFailure.SIZE_LIMIT)
                        val bytes = source.readByteArray()
                        val metaCharset = if (html) htmlCharset.find(
                            String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1),
                        )?.groupValues?.get(1) else null
                        val charset = type?.charset(null)
                            ?: metaCharset?.let { name -> runCatching { Charset.forName(name) }.getOrNull() }
                            ?: Charsets.UTF_8
                        status.copy(text = String(bytes, charset), html = html)
                    }
                } catch (_: IOException) {
                    Page(failure = WebResearchReadFailure.NETWORK)
                } catch (_: IllegalArgumentException) {
                    Page(failure = WebResearchReadFailure.MEDIA_TYPE)
                }
                continuation.resume(page)
            }
        })
    }

    private val htmlCharset = Regex("""(?i)<meta[^>]*charset\s*=\s*["']?([A-Za-z0-9_-]+)""")
}

private fun webSearchDocument(html: String): Document? {
    val doc = Jsoup.parse(html)
    if (doc.title().lowercase(Locale.ROOT).let { it.startsWith("just a moment") || it.contains("attention required") } ||
        doc.selectFirst("#challenge-form, form[action*=anomaly.js], #cf-challenge-running") != null) return null
    return doc
}

private fun Document.removePageChrome() {
    select("script,style,noscript,svg,nav,header,footer,aside,form,[hidden],[aria-hidden=true],.navigation,.breadcrumb,.breadcrumbs,#menu,#header,#footer").remove()
}

/** Ordered text from the response body, with stable line numbers for quotation checks. */
internal fun webResearchPageLines(body: String, html: Boolean): List<String> {
    val blocks = if (html) {
        val doc = webSearchDocument(body) ?: return emptyList()
        doc.removePageChrome()
        val main = doc.selectFirst(".markdown-body,.article-body,article")
            ?: doc.selectFirst("main,[role=main],#main,#content") ?: doc.body()
        val children = main.select("h1,h2,h3,h4,h5,p,li,tr,blockquote,pre,dt,dd")
        if (children.isEmpty()) sequenceOf(main.text())
        else children.asSequence().filter { block ->
            block.parents().none { parent ->
                parent.tagName() in researchContainingBlocks || parent.tagName() == "li" && block.tagName() != "li"
            }
        }.map { block ->
            if (block.tagName() != "li") block.text()
            else block.clone().apply { select("ul,ol").remove() }.text()
        }
    } else body.lineSequence()
    var remaining = 48_000
    val lines = blocks.map { cleanWebSearchText(it.replace(Regex("\\s+"), " "), 4_000) }
        .filter(String::isNotBlank).take(600).takeWhile {
            remaining -= it.length
            remaining >= 0
        }.toList()
    return lines.takeIf { it.sumOf(String::length) >= 40 }.orEmpty()
}

private val researchContainingBlocks = setOf("tr", "blockquote", "pre", "dd")

/** A bounded, query-relevant excerpt; a search snippet never masquerades as a fetched page. */
internal fun webSearchPageExcerpt(html: String, query: String): String? = extractWebPage(html, query, htmlPage = true)?.text

internal data class WebPageExcerpt(val text: String, val dates: WebPageDates)

internal fun extractWebPage(html: String, query: String, htmlPage: Boolean): WebPageExcerpt? {
    if (html.length > 300_000) return null
    if (!htmlPage) return cleanWebSearchText(html, WEB_SEARCH_BODY_CHARS)
        .takeIf { it.codePointCount(0, it.length) >= 40 }?.let { WebPageExcerpt(it, WebPageDates()) }
    val doc = webSearchDocument(html) ?: return null
    val dates = doc.pageDates()
    doc.removePageChrome()
    val main = doc.selectFirst(".article-body,article,main,[role=main],#main,#content") ?: doc.body()
    val blocks = main.select("h1,h2,h3,h4,p,li,tr").take(500)
        .map { it.tagName() to cleanWebSearchText(it.text(), 600) }
        .filter { it.second.isNotBlank() }.distinctBy { it.second }
    val words = Regex("[一-龯々]{2,}|[ァ-ヺー]{2,}|[A-Za-z0-9]{2,}").findAll(query)
        .map { it.value.lowercase(Locale.ROOT) }.distinct().take(24).toList()
    val ranking = blocks.indices.sortedByDescending { index ->
        val block = blocks[index]
        words.sumOf { word -> if (block.second.lowercase(Locale.ROOT).contains(word)) word.length else 0 } * 10 +
            if (block.first.startsWith("h")) 1 else 0
    }
    val selected = linkedSetOf<Int>()
    ranking.take(2).forEach { index ->
        listOf(index, index + 1, index + 2, index - 1).filter { it in blocks.indices }.forEach(selected::add)
    }
    val text = if (selected.isEmpty()) main.text() else selected.joinToString("\n") { blocks[it].second }
    return cleanWebSearchText(text, WEB_SEARCH_BODY_CHARS).takeIf { it.codePointCount(0, it.length) >= 40 }
        ?.let { WebPageExcerpt(it, dates) }
}

private fun Document.pageDates(): WebPageDates {
    fun declaredDate(property: String, item: String): LocalDate? =
        select("meta[property='$property'][content], meta[itemprop='$item'][content], time[itemprop='$item'][datetime]")
            .mapNotNull { element ->
                val date = element.attr(if (element.tagName() == "time") "datetime" else "content").trim()
                runCatching { LocalDate.parse(date) }.getOrNull()
                    ?: runCatching { OffsetDateTime.parse(date).toLocalDate() }.getOrNull()
            }.distinct().singleOrNull()
    return WebPageDates(declaredDate("article:published_time", "datePublished"), declaredDate("article:modified_time", "dateModified"))
}
