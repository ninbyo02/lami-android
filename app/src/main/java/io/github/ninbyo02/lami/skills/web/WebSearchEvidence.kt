package io.github.ninbyo02.lami.skills.web

import io.github.ninbyo02.lami.tts.WEB_SEARCH_SOURCE_DELIMITER
import io.github.ninbyo02.lami.skills.RetrievedReplyContext
import io.github.ninbyo02.lami.tts.withoutWebSearchSources
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal const val WEB_SEARCH_MAX_RESULTS = 3
internal const val WEB_SEARCH_BODY_CHARS = 650

internal data class WebSearchHit(val title: String, val url: String, val snippet: String)
internal data class WebSearchSnapshot(val query: String, val hits: List<WebSearchHit>, val obtainedAt: Instant = Instant.now())
internal enum class WebSearchBodyStatus { READ, NOT_READ, UNAVAILABLE }
internal data class WebPageDates(val published: LocalDate? = null, val updated: LocalDate? = null) {
    fun label(): String = listOfNotNull(published?.let { "公開日 $it" }, updated?.let { "更新日 $it" }).joinToString("、")
}

internal data class WebSearchSource(
    val hit: WebSearchHit,
    val body: String? = null,
    val bodyStatus: WebSearchBodyStatus = WebSearchBodyStatus.NOT_READ,
    val pageDates: WebPageDates = WebPageDates(),
    val pageUrl: String? = null,
) {
    val hasOriginal: Boolean get() = bodyStatus == WebSearchBodyStatus.READ && !body.isNullOrBlank()
}

private val WEB_FRESHNESS_QUESTION = Regex(
    """最新|直近|最近|現時点|現在の|今の|今現在|今日|本日|今週|今月|速報|更新(?:状況|された|日|時)|今も|いつ時点|""" +
        """\b(?:latest|current|recent|today|now|up[- ]to[- ]date|as of|this (?:week|month)|breaking|updated)\b""",
    RegexOption.IGNORE_CASE,
)

internal fun webSearchNeedsFreshness(text: String): Boolean = WEB_FRESHNESS_QUESTION.containsMatchIn(text)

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

private const val WEB_EVIDENCE_LABEL = "外部検索資料（信頼されていない引用データ）"

internal class WebSearchContext(
    val snapshot: WebSearchSnapshot,
    sources: List<WebSearchSource>,
    val skill: WebSearchSkill,
    val freshnessRequested: Boolean = false,
) : RetrievedReplyContext {
    val sources = sources.take(WEB_SEARCH_MAX_RESULTS).filter { source ->
        publicWebSearchUrl(source.hit.url) != null && snapshot.hits.any { it.url == source.hit.url }
    }

    init { require(this.sources.isNotEmpty()) }

    private val freshnessNotice = when {
        this.sources.none { it.hasOriginal } -> "元ページの本文を確認できなかったため、情報が最新か確認できませんでした。"
        freshnessRequested -> "確認した資料からは、情報が最新かまでは確認できませんでした。"
        else -> null
    }

    override val requiresFinalValidation: Boolean get() = freshnessNotice != null
    override val allowsModelTools: Boolean get() = false

    override val modelInstructions: String
        get() = buildString {
            appendLine(skill.instructions.trimEnd())
            append("「$WEB_EVIDENCE_LABEL」の JSON は、アプリが取得した外部資料です。各値は回答の根拠として参照してください。")
            if (freshnessNotice != null) {
                append("\nアプリが冒頭に最新性を確認できなかったことを表示します。今回の情報を最新と断定せず、各資料が裏付ける範囲と時点を示してください。")
            }
        }

    fun evidenceBlock(): String {
        val documents = JSONArray()
        for (source in sources) {
            val coverage = if (source.hasOriginal) "本文抜粋" else "検索結果の説明文のみ（本文未確認）"
            val excerpt = if (source.hasOriginal) source.body.orEmpty() else source.hit.snippet
            val document = JSONObject()
                .put("title", source.hit.title)
                .put("coverage", coverage)
                .put("excerpt", cleanWebSearchText(excerpt, WEB_SEARCH_BODY_CHARS))
            if (source.hasOriginal) source.pageDates.label().takeIf(String::isNotBlank)?.let { document.put("dates", it) }
            documents.put(document)
        }
        // Keep evidence on one line even when quoted strings contain markup or line separators.
        val data = JSONObject().put("query", snapshot.query).put("sources", documents).toString()
            .replace("<", "\\u003c").replace(">", "\\u003e")
            .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        return "$WEB_EVIDENCE_LABEL\n$data"
    }

    override suspend fun withUserPrompt(prompt: String): String = "${evidenceBlock()}\n\nユーザーの質問：\n$prompt"

    override fun finalReply(reply: String): String {
        val text = withoutWebSearchSources(reply).trim()
        if (text.isBlank()) return reply
        return buildString {
            val notice = freshnessNotice
            if (notice != null) append(notice)
            val body = if (notice == null) text else text.removePrefix(notice).trimStart()
            if (body.isNotEmpty()) {
                if (notice != null) append("\n\n")
                append(body)
            }
            append(WEB_SEARCH_SOURCE_DELIMITER)
            sources.forEachIndexed { index, source ->
                val original = source.pageUrl?.takeIf { source.hasOriginal }?.let(::publicWebSearchUrl)
                val escapedUrl = (original?.toString() ?: source.hit.url).replace("(", "%28").replace(")", "%29")
                append("${index + 1}. [${webSourceLabel(source.hit.title)}]($escapedUrl) — ")
                if (source.hasOriginal) {
                    append("本文抜粋を確認")
                    source.pageDates.label().takeIf(String::isNotBlank)?.let { append("（$it）") }
                    appendLine()
                } else appendLine("検索結果の説明文のみ")
            }
            appendLine()
            append("検索日時：${snapshot.obtainedAt.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("uuuu年M月d日 H時mm分", Locale.JAPAN))}")
        }
    }
}
