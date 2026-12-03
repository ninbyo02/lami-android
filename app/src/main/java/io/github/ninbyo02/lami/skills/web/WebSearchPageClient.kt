package io.github.ninbyo02.lami.skills.web

import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup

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

internal object WebSearchPageClient : WebSearchPageReader {
    private const val MAX_BODY_BYTES = 262_144L
    private val client = OkHttpClient.Builder()
        .dns(PublicWebSearchDns())
        .callTimeout(4, TimeUnit.SECONDS)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    override suspend fun read(hit: WebSearchHit, query: String): WebSearchSource = withContext(Dispatchers.IO) {
        var url = publicWebSearchUrl(hit.url) ?: return@withContext WebSearchSource(hit, bodyStatus = WebSearchBodyStatus.UNAVAILABLE)
        repeat(3) { redirectCount ->
            val response = get(url.toString()) ?: return@withContext WebSearchSource(hit, bodyStatus = WebSearchBodyStatus.UNAVAILABLE)
            if (response.status in listOf(301, 302, 303, 307, 308)) {
                if (redirectCount == 2) return@withContext WebSearchSource(hit, bodyStatus = WebSearchBodyStatus.UNAVAILABLE)
                url = response.location?.let(url::resolve)?.toString()?.let(::publicWebSearchUrl)
                    ?: return@withContext WebSearchSource(hit, bodyStatus = WebSearchBodyStatus.UNAVAILABLE)
            } else {
                val text = if (response.status == 200) webSearchPageExcerpt(response.text, query) else null
                return@withContext if (text != null) WebSearchSource(hit, text, WebSearchBodyStatus.READ)
                    else WebSearchSource(hit, bodyStatus = WebSearchBodyStatus.UNAVAILABLE)
            }
        }
        WebSearchSource(hit, bodyStatus = WebSearchBodyStatus.UNAVAILABLE)
    }

    private data class Page(val status: Int, val location: String?, val text: String)

    private suspend fun get(url: String): Page? = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(Request.Builder().url(url)
            .header("User-Agent", "LAMI-Android-WebSearch/1.0")
            .header("Accept", "text/html,text/plain;q=0.8")
            .build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resume(null) }
            override fun onResponse(call: Call, response: Response) {
                val page = runCatching {
                    response.use {
                        if (it.code in listOf(301,302,303,307,308)) return@use Page(it.code, it.header("Location"), "")
                        if (!it.isSuccessful) return@use Page(it.code, null, "")
                        val body = it.body ?: return@use null
                        val type = body.contentType()
                        if (type == null || type.type != "text" || type.subtype !in listOf("html", "plain")) return@use null
                        if (body.contentLength() > MAX_BODY_BYTES) return@use null
                        val source = body.source()
                        if (source.request(MAX_BODY_BYTES + 1)) return@use null
                        val bytes = source.readByteArray()
                        val metaCharset = Regex("(?i)<meta[^>]*charset\\s*=\\s*[\\\"']?([A-Za-z0-9_-]+)")
                            .find(String(bytes.take(4096).toByteArray(), Charsets.ISO_8859_1))?.groupValues?.get(1)
                        val charset = type.charset(null) ?: metaCharset?.let { name -> runCatching { Charset.forName(name) }.getOrNull() } ?: Charsets.UTF_8
                        Page(it.code, null, String(bytes, charset))
                    }
                }.getOrNull()
                if (continuation.isActive) continuation.resume(page)
            }
        })
    }
}

/** A bounded, query-relevant excerpt; a search snippet never masquerades as a fetched page. */
internal fun webSearchPageExcerpt(html: String, query: String): String? {
    if (html.length > 300_000) return null
    val doc = Jsoup.parse(html)
    if (doc.title().lowercase(Locale.ROOT).let { it.startsWith("just a moment") || it.contains("attention required") } ||
        doc.selectFirst("#challenge-form, form[action*=anomaly.js], #cf-challenge-running") != null) return null
    doc.select("script,style,noscript,svg,nav,header,footer,aside,form,[hidden],[aria-hidden=true],.navigation,.breadcrumb,.breadcrumbs,#menu,#header,#footer").remove()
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
}
