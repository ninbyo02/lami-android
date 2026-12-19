package io.github.ninbyo02.lami.skills.web

import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class SavedResearch(
    val directory: File,
    val topic: String,
    val startedAt: Instant,
    val searches: Int,
    val failedSearches: Int,
    val documents: Int,
    val quotes: Int,
    val unresolved: Int,
    val probeKnown: Int?,
    val probeTotal: Int?,
    val saturated: Boolean,
    val stop: ResearchStop,
) {
    val report: File get() = directory.resolve("report.html")
    val filename: String get() = "lami-research-" + startedAt.atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss", Locale.ROOT))

    fun writeZip(output: OutputStream) {
        ZipOutputStream(output).use { zip ->
            for (file in directory.walkTopDown().filter(File::isFile)) {
                zip.putNextEntry(ZipEntry(file.relativeTo(directory).invariantSeparatorsPath))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }
}

internal class ResearchReportStore(private val root: File) {
    suspend fun save(run: ResearchRun): SavedResearch = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val staging = root.resolve(".$id")
        val destination = root.resolve(id)
        check(staging.resolve("sources").mkdirs()) { "Could not create research output directory" }
        try {
            for (document in run.documents) {
                currentCoroutineContext().ensureActive()
                staging.resolve(sourcePath(document.id)).writeText(document.original.lines.joinToString("\n", postfix = "\n"))
            }
            val log = researchLog(run)
            staging.resolve("search-log.json").writeText(log.toString(2) + "\n")
            staging.resolve("report.html").writeText(researchHtml(run))
            currentCoroutineContext().ensureActive()
            check(staging.renameTo(destination)) { "Could not publish research output" }
            savedResearch(destination, log)
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    suspend fun latest(): SavedResearch? = withContext(Dispatchers.IO) {
        root.listFiles().orEmpty().asSequence().filter { !it.name.startsWith('.') && it.isDirectory }
            .sortedByDescending { it.lastModified() }
            .filter { it.resolve("report.html").isFile }
            .firstNotNullOfOrNull { directory ->
                runCatching { savedResearch(directory, JSONObject(directory.resolve("search-log.json").readText())) }.getOrNull()
            }
    }

    private fun savedResearch(directory: File, log: JSONObject): SavedResearch {
        val totals = log.getJSONObject("totals")
        val probe = log.optJSONObject("probe")
        return SavedResearch(
            directory = directory, topic = log.getString("topic"), startedAt = Instant.parse(log.getString("started_at")),
            searches = totals.getInt("searches"), failedSearches = totals.getInt("failed_searches"),
            documents = totals.getInt("documents"), quotes = totals.getInt("quotes"),
            unresolved = log.getJSONArray("unresolved_issues").length(),
            probeKnown = probe?.getInt("known"), probeTotal = probe?.getInt("total"),
            saturated = probe?.optBoolean("saturated") == true, stop = ResearchStop.valueOf(log.getString("stop")),
        )
    }
}

private fun sourcePath(id: String): String = "sources/$id.txt"
private fun ResearchSearchStatus.failed(): Boolean = this in setOf(ResearchSearchStatus.FAILED, ResearchSearchStatus.INTERRUPTED)

internal fun researchLog(run: ResearchRun): JSONObject = JSONObject().apply {
    put("schema", 1)
    put("topic", run.topic)
    put("started_at", run.startedAt.toString())
    put("stop", run.stop.name)
    put("unresolved_issues", JSONArray(run.unresolvedIssues))
    put("totals", JSONObject().apply {
        put("searches", run.searches.size)
        put("failed_searches", run.searches.count { it.status.failed() })
        put("returned_hits", run.searches.sumOf { it.hits.size })
        put("source_requests", run.fetches.size)
        put("documents", run.documents.size)
        put("quotes", run.quoteCount)
        put("model_failures", run.modelFailures)
    })
    put("searches", JSONArray(run.searches.map { attempt ->
        JSONObject().apply {
            put("number", attempt.number)
            put("phase", attempt.phase.name)
            put("route", attempt.route.name)
            put("query", attempt.query)
            put("started_at", attempt.startedAt.toString())
            put("status", attempt.status.name)
            put("hits", JSONArray(attempt.hits.map { candidate ->
                JSONObject().put("title", candidate.title).put("url", candidate.url)
                    .put("aliases", JSONArray(candidate.aliases))
            }))
        }
    }))
    put("fetches", JSONArray(run.fetches.map { fetch ->
        JSONObject().put("search", fetch.searchNumber).put("url", fetch.requestedUrl)
            .put("document", fetch.documentId).put("failure", fetch.failure?.name).put("http_status", fetch.httpStatus)
    }))
    put("documents", JSONArray(run.documents.map { document ->
        JSONObject().put("id", document.id).put("title", document.title).put("url", document.original.url)
            .put("read_at", document.readAt.toString()).put("file", sourcePath(document.id))
            .put("lines", document.original.lines.size)
            .put("indexed_publication", document.indexedPublication)
            .put("developer_scope", document.developerScope?.toString())
    }))
    put("findings", JSONArray(run.issues.mapIndexed { index, issue ->
        val finding = run.findings[index]
        JSONObject().put("question", issue.question).put("summary", finding?.summary)
            .put("covered", finding?.covered == true)
            .put("quotes", JSONArray(finding?.quotes.orEmpty().map {
                JSONObject().put("document", it.documentId).put("line", it.line).put("text", it.text).put("role", it.role.name)
                    .put("matched_model_row", it.fromModelRow)
            }))
    }))
    run.probe?.let { probe ->
        put("probe", JSONObject().apply {
            put("searches", JSONArray(probe.searches))
            put("answered_routes", JSONArray(probe.answeredRoutes.map(ResearchRoute::name)))
            put("known_before_probe", JSONArray(probe.previouslyKnown.sorted()))
            put("known", probe.knownHits)
            put("total", probe.hits.size)
            put("min_sample", RESEARCH_MIN_PROBE_HITS)
            put("threshold_percent", RESEARCH_KNOWN_PERCENT)
            put("saturated", probe.saturated)
            put("open_issues", JSONArray(probe.openIssues))
            put("hold", JSONArray(probe.holds.map(ResearchProbeHold::name)))
            put("hits", JSONArray(probe.hits.map { hit ->
                JSONObject().put("urls", JSONArray(hit.urls)).put("known", hit.known)
                    .put("routes", JSONArray(hit.routes.map(ResearchRoute::name)))
            }))
        })
    }
}

internal fun researchHtml(run: ResearchRun): String = buildString {
    appendLine("""<!doctype html><html lang="ja"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">""")
    appendLine("<title>深掘り調査</title><style>$reportCss</style></head><body><main>")
    appendLine("<h1>深掘り調査</h1><p class=\"topic\">${run.topic.html()}</p>")
    val date = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm z", Locale.JAPAN)
    appendLine("<p>${date.format(run.startedAt.atZone(ZoneId.systemDefault()))}</p>")
    appendLine("<p>検索 ${run.searches.size} 回 · 保存本文 ${run.documents.size} 件 · 照合済み引用 ${run.quoteCount} 件</p>")
    appendLine("<section><h2>調査結果</h2>")
    for ((index, issue) in run.issues.withIndex()) {
        val finding = run.findings[index]
        appendLine("<h3>${issue.question.html()}</h3>")
        finding?.summary?.let { appendLine("<p>${it.html()}</p>") }
        if (finding?.covered != true) appendLine("<p>未充足</p>")
        for (quote in finding?.quotes.orEmpty()) {
            val match = if (quote.fromModelRow) " · モデル行を照合" else ""
            appendLine("<blockquote>${quote.text.html()}<footer><a href=\"#${quote.documentId}\">${quote.documentId}</a> ${quote.line}行目 · ${quote.role.label}$match</footer></blockquote>")
        }
    }
    if (run.quoteCount > 0) {
        appendLine("<p>引用は保存本文の該当行と照合しました。資料の出自は書誌索引または開発元候補のURL範囲を使って確認しました。</p>")
    }
    if (run.modelFailures > 0) appendLine("<p>ローカルモデルの応答を利用できなかった処理が ${run.modelFailures} 回ありました。</p>")
    appendLine("</section><section><h2>飽和判定</h2><p>${run.stop.label}</p>")
    val probe = run.probe
    if (probe == null) appendLine("<p>飽和確認の検索は完了していません。</p>") else {
        val rate = if (probe.hits.isEmpty()) "算出不可" else String.format(
            Locale.ROOT, "%.1f%%", 100.0 * probe.knownHits / probe.hits.size,
        )
        appendLine("<p>${probe.hits.size} 件中 ${probe.knownHits} 件が既知（$rate）。応答経路 ${probe.answeredRoutes.size}。")
        appendLine("検索番号 ${probe.searches.joinToString("、")} の実行前に取得した候補と照合しました。</p>")
        if (probe.holds.isNotEmpty()) appendLine("<ul>${probe.holds.joinToString("") { "<li>${it.label}</li>" }}</ul>")
        if (probe.openIssues.isNotEmpty()) {
            appendLine("<p>判定時の未充足論点</p><ul>${probe.openIssues.joinToString("") { "<li>${it.html()}</li>" }}</ul>")
        }
    }
    appendLine("</section><section><h2>保存した本文</h2><ol>")
    for (document in run.documents) {
        appendLine("<li id=\"${document.id}\">${document.id} <a href=\"${document.original.url.html()}\">${document.title.html()}</a> · <a href=\"${sourcePath(document.id)}\">保存本文</a></li>")
    }
    appendLine("</ol><p>保存範囲は取得した HTML／テキストから最大600行です。</p></section>")
    appendLine("<section><h2>検索記録</h2><table><thead><tr><th>回</th><th>段階</th><th>経路</th><th>検索語</th><th>結果</th></tr></thead><tbody>")
    for (attempt in run.searches) {
        val status = when (attempt.status) {
            ResearchSearchStatus.HITS -> "${attempt.hits.size} 件"
            ResearchSearchStatus.EMPTY -> "0 件"
            ResearchSearchStatus.FAILED -> "失敗"
            ResearchSearchStatus.INTERRUPTED -> "中断"
        }
        val phase = if (attempt.phase == ResearchSearchPhase.PROBE) "飽和確認" else "探索"
        appendLine("<tr><td>${attempt.number}</td><td>$phase</td><td>${attempt.route.label}</td><td>${attempt.query.html()}</td><td>$status</td></tr>")
    }
    appendLine("</tbody></table><p>候補 URL と判定の内訳は ZIP 内の <a href=\"search-log.json\">検索記録</a> にあります。</p>")
    val failures = run.fetches.filter { it.failure != null }
    if (failures.isNotEmpty()) {
        appendLine("<details><summary>本文を保存できなかった資料（${failures.size}件）</summary><ul>")
        for (fetch in failures) {
            val reason = when (fetch.failure) {
                WebResearchReadFailure.MEDIA_TYPE -> "対応外の形式（PDF等）"
                WebResearchReadFailure.SIZE_LIMIT -> "取得サイズ上限"
                WebResearchReadFailure.HTTP -> "HTTP ${fetch.httpStatus ?: "エラー"}"
                WebResearchReadFailure.NETWORK -> "接続失敗"
                WebResearchReadFailure.INVALID_URL -> "利用できない URL"
                else -> "本文を抽出できなかった"
            }
            appendLine("<li><a href=\"${fetch.requestedUrl.html()}\">${fetch.requestedUrl.html()}</a> · $reason</li>")
        }
        appendLine("</ul></details>")
    }
    appendLine("</section></main></body></html>")
}

private fun String.html(): String = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\"", "&quot;").replace("'", "&#39;")

private const val reportCss = """
    :root{color-scheme:light dark;font:100%/1.65 system-ui,sans-serif}
    body{margin:0}main{max-width:54rem;margin:auto;padding:1.5rem 1rem 3rem}
    h1,h2,h3{line-height:1.35}section{border-top:1px solid GrayText;margin-top:1.4rem}
    .topic{font-size:1.1rem;white-space:pre-wrap}
    blockquote{border-inline-start:3px solid GrayText;padding-inline-start:1rem;margin:1rem 0}
    footer,summary{font-size:.9rem}table{border-collapse:collapse;width:100%}
    th,td{text-align:left;vertical-align:top;border-bottom:1px solid GrayText;padding:.4rem}
    td:nth-child(2),td:nth-child(3),td:last-child{white-space:nowrap}a{overflow-wrap:anywhere}
"""
