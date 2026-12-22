package io.github.ninbyo02.lami.skills.web

import java.time.Instant
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

internal const val RESEARCH_HITS_PER_SEARCH = 8
internal const val RESEARCH_TOPIC_LIMIT = 800
internal const val RESEARCH_MIN_PROBE_HITS = 8
internal const val RESEARCH_KNOWN_PERCENT = 75

internal enum class ResearchRoute(val label: String) {
    WEB("DuckDuckGo"), SCHOLARLY("Crossref"),
}

internal enum class ResearchSearchPhase { DISCOVERY, PROBE }
internal enum class ResearchSearchStatus { HITS, EMPTY, FAILED, INTERRUPTED }

internal data class ResearchCandidate(
    val title: String,
    val url: String,
    val aliases: List<String> = emptyList(),
) {
    val keys: Set<String> get() = (listOf(url) + aliases).mapNotNull(::researchUrlKey).toSet()
}

internal data class ResearchSearchAttempt(
    val number: Int,
    val phase: ResearchSearchPhase,
    val route: ResearchRoute,
    val query: String,
    val startedAt: Instant,
    val status: ResearchSearchStatus,
    val hits: List<ResearchCandidate> = emptyList(),
)

internal enum class ResearchProbeHold(val label: String) {
    SINGLE_ROUTE("応答した検索経路が2つ未満"),
    INSUFFICIENT_SAMPLE("重複を除いた候補が8件未満"),
    BELOW_THRESHOLD("既知率が75%未満"),
    OPEN_ISSUES("一次資料で確認できなかった論点がある"),
}

internal data class ResearchProbeHit(val urls: List<String>, val routes: Set<ResearchRoute>, val known: Boolean)

internal data class ResearchProbe(
    val searches: List<Int>,
    val previouslyKnown: Set<String>,
    val answeredRoutes: Set<ResearchRoute>,
    val hits: List<ResearchProbeHit>,
    val openIssues: List<String>,
    val holds: List<ResearchProbeHold>,
) {
    val knownHits: Int get() = hits.count(ResearchProbeHit::known)
    val saturated: Boolean get() = holds.isEmpty()
}

internal fun assessResearchProbe(
    previouslyKnown: Set<String>,
    attempts: List<ResearchSearchAttempt>,
    openIssues: List<String>,
): ResearchProbe {
    val answered = attempts.filter { it.status in setOf(ResearchSearchStatus.HITS, ResearchSearchStatus.EMPTY) }
    val groups = mutableListOf<ProbeGroup>()
    for (attempt in answered) for (hit in attempt.hits) {
        val keys = hit.keys
        if (keys.isEmpty()) continue
        val overlapping = groups.filter { group -> group.keys.any(keys::contains) }
        groups.removeAll(overlapping.toSet())
        groups += ProbeGroup(
            keys + overlapping.flatMap { it.keys },
            (listOf(hit.url) + hit.aliases + overlapping.flatMap { it.urls }).distinct(),
            setOf(attempt.route) + overlapping.flatMap { it.routes },
        )
    }
    val routes = answered.map { it.route }.toSet()
    val hits = groups.map { group ->
        ResearchProbeHit(group.urls, group.routes, group.keys.any(previouslyKnown::contains))
    }
    val holds = buildList {
        if (routes.size < 2) add(ResearchProbeHold.SINGLE_ROUTE)
        if (hits.size < RESEARCH_MIN_PROBE_HITS) add(ResearchProbeHold.INSUFFICIENT_SAMPLE)
        if (hits.isNotEmpty() && hits.count(ResearchProbeHit::known) * 100 < hits.size * RESEARCH_KNOWN_PERCENT) {
            add(ResearchProbeHold.BELOW_THRESHOLD)
        }
        if (openIssues.isNotEmpty()) add(ResearchProbeHold.OPEN_ISSUES)
    }
    return ResearchProbe(attempts.map { it.number }, previouslyKnown.toSet(), routes, hits, openIssues, holds)
}

private data class ProbeGroup(val keys: Set<String>, val urls: List<String>, val routes: Set<ResearchRoute>)

internal fun researchUrlKey(raw: String): String? {
    val url = publicWebSearchUrl(raw) ?: return null
    if (url.host in setOf("doi.org", "dx.doi.org")) {
        return "doi:" + url.pathSegments.joinToString("/").trimEnd('/').lowercase(Locale.ROOT)
    }
    if (url.host in setOf("arxiv.org", "www.arxiv.org") && url.pathSegments.first() in setOf("abs", "pdf", "html")) {
        return "arxiv:" + url.pathSegments.drop(1).joinToString("/").removeSuffix(".pdf").trimEnd('/')
    }
    val key = url.newBuilder()
    for (name in url.queryParameterNames) {
        if (name.startsWith("utm_", ignoreCase = true) || name in setOf("fbclid", "gclid", "msclkid")) {
            key.removeAllQueryParameters(name)
        }
    }
    return key.encodedPath(url.encodedPath.trimEnd('/').ifEmpty { "/" }).build().toString()
}

internal suspend fun searchResearchCrossref(query: String): List<ResearchCandidate> {
    val url = "https://api.crossref.org/works".toHttpUrl().newBuilder()
        .addQueryParameter("query.bibliographic", query)
        .addQueryParameter("rows", RESEARCH_HITS_PER_SEARCH.toString())
        .addQueryParameter("select", "DOI,title,URL")
        .build()
    val json = WebSearchPageClient.shared.readResearchIndex(url) ?: error("Crossref request failed")
    return parseResearchCrossref(json)
}

internal fun parseResearchCrossref(json: String): List<ResearchCandidate> {
    val root = JSONObject(json)
    check(root.optString("status") == "ok")
    val items = root.getJSONObject("message").getJSONArray("items")
    val hits = buildList {
        for (index in 0 until minOf(items.length(), RESEARCH_HITS_PER_SEARCH)) {
            val item = items.optJSONObject(index) ?: continue
            val doi = item.optString("DOI").takeIf { it.startsWith("10.") && it.contains('/') }
            val doiUrl = doi?.let {
                "https://doi.org/".toHttpUrl().newBuilder().addPathSegments(it).build().toString()
            }
            val url = publicWebSearchUrl(item.optString("URL"))?.toString() ?: doiUrl ?: continue
            val title = cleanWebSearchText(item.optJSONArray("title")?.optString(0).orEmpty(), 180)
            if (title.isBlank()) continue
            add(ResearchCandidate(title, url, listOfNotNull(doiUrl).filter { it != url }))
        }
    }
    check(hits.isNotEmpty() || items.length() == 0)
    return hits
}
