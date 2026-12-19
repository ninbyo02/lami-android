package io.github.ninbyo02.lami.skills.web

import io.github.ninbyo02.lami.tts.WEB_SEARCH_SOURCE_DELIMITER
import io.github.ninbyo02.lami.skills.RetrievedReplyContext
import io.github.ninbyo02.lami.tts.withoutWebSearchSources
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal const val WEB_SEARCH_MAX_RESULTS = 3
internal const val WEB_SEARCH_BODY_CHARS = 650

internal data class WebSearchHit(val title: String, val url: String, val snippet: String)
internal data class WebSearchSnapshot(val query: String, val hits: List<WebSearchHit>, val obtainedAt: Instant = Instant.now())
internal enum class WebSearchBodyStatus { READ, NOT_READ, UNAVAILABLE }
internal data class WebSearchSource(
    val hit: WebSearchHit,
    val body: String? = null,
    val bodyStatus: WebSearchBodyStatus = WebSearchBodyStatus.NOT_READ,
)

/** Only public DNS names are eligible. The fetcher's DNS policy additionally checks resolved addresses. */
internal fun publicWebSearchUrl(raw: String): HttpUrl? {
    if (raw.length > 2048) return null
    val url = raw.toHttpUrlOrNull() ?: return null
    if (url.scheme != "https" || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    val host = url.host.lowercase(Locale.ROOT).trimEnd('.')
    if (!host.contains('.') || host.contains(':') || host.all { it.isDigit() || it == '.' }) return null
    if (host == "localhost" || listOf(".localhost", ".local", ".internal", ".lan", ".home", ".invalid", ".test").any(host::endsWith)) return null
    return url.newBuilder().fragment(null).build()
}

internal fun duckDuckGoSearchUrl(query: String): String = "https://duckduckgo.com/".toHttpUrlOrNull()!!
    .newBuilder().addQueryParameter("q", query).addQueryParameter("kl", "jp-jp").build().toString()

internal fun parseDuckDuckGoSnapshot(
    query: String,
    json: String,
    maxResults: Int = WEB_SEARCH_MAX_RESULTS,
    acceptEmpty: Boolean = false,
): WebSearchSnapshot? {
    if (json.length > 131_072) return null
    val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
    if (root.optBoolean("challenge")) return null
    val rows = root.optJSONArray("results") ?: return null
    val seen = hashSetOf<String>()
    val hits = buildList {
        for (index in 0 until minOf(rows.length(), 20)) {
            val row = rows.optJSONObject(index) ?: continue
            val url = publicWebSearchUrl(row.optString("url")) ?: continue
            if (url.host == "duckduckgo.com" || url.host.endsWith(".duckduckgo.com") || url.host == "duck.ai") continue
            val title = cleanWebSearchText(row.optString("title"), 160)
            if (title.isBlank() || !seen.add(url.toString())) continue
            add(WebSearchHit(title, url.toString(), cleanWebSearchText(row.optString("snippet"), 1200)))
            if (size == maxResults) break
        }
    }
    return if (hits.isNotEmpty() || acceptEmpty && root.optBoolean("noResults") && rows.length() == 0)
        WebSearchSnapshot(query, hits) else null
}

internal fun cleanWebSearchText(text: String, maxCodePoints: Int): String {
    val cleaned = text.replace(Regex("[\\p{Cc}\\p{Cf}&&[^\\n\\t]]"), "")
        .replace(Regex("[ \\t]+"), " ").replace(Regex("\n{3,}"), "\n\n").trim()
    val end = cleaned.offsetByCodePoints(0, minOf(cleaned.codePointCount(0, cleaned.length), maxCodePoints))
    return cleaned.substring(0, end)
}

private fun webSourceLabel(text: String): String = text.replace(Regex("[\\[\\]\\\\*_`<>\\r\\n]"), " ").trim()

internal class WebSearchContext(
    val snapshot: WebSearchSnapshot,
    sources: List<WebSearchSource>,
    val skill: WebSearchSkill,
) : RetrievedReplyContext {
    val sources = sources.take(WEB_SEARCH_MAX_RESULTS).filter { source ->
        publicWebSearchUrl(source.hit.url) != null && snapshot.hits.any { it.url == source.hit.url }
    }

    init { require(this.sources.isNotEmpty()) }

    fun note(): String = buildString {
        appendLine("アプリがDuckDuckGoで今回の質問を検索して取得した資料です。")
        appendLine(skill.instructions)
        appendLine("検索語：${snapshot.query}")
        sources.forEachIndexed { index, source ->
            appendLine("\n資料${index + 1}：${source.hit.title}")
            appendLine(if (source.bodyStatus == WebSearchBodyStatus.READ && !source.body.isNullOrBlank()) "取得範囲：本文抜粋" else "取得範囲：検索結果の説明文のみ（本文未確認）")
            appendLine(cleanWebSearchText(source.body?.takeIf(String::isNotBlank) ?: source.hit.snippet, WEB_SEARCH_BODY_CHARS))
        }
    }

    override fun withPrompt(prompt: String): String = "${note()}\n\nユーザーの質問：\n$prompt"

    override fun finalReply(reply: String): String = if (withoutWebSearchSources(reply).isBlank()) reply else buildString {
        append(withoutWebSearchSources(reply).trimEnd())
        append(WEB_SEARCH_SOURCE_DELIMITER)
        sources.forEachIndexed { index, source ->
            val escapedUrl = source.hit.url.replace("(", "%28").replace(")", "%29")
            append("${index + 1}. [${webSourceLabel(source.hit.title)}]($escapedUrl) — ")
            appendLine(if (source.bodyStatus == WebSearchBodyStatus.READ) "本文抜粋を確認" else "検索結果の説明文のみ")
        }
        appendLine()
        append("検索日時：${snapshot.obtainedAt.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("uuuu年M月d日 H時mm分", Locale.JAPAN))}")
    }
}
