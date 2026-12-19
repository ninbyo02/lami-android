package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.web.LocalResearch
import io.github.ninbyo02.lami.skills.web.ResearchCandidate
import io.github.ninbyo02.lami.skills.web.ResearchDocument
import io.github.ninbyo02.lami.skills.web.ResearchExcerpt
import io.github.ninbyo02.lami.skills.web.ResearchIssue
import io.github.ninbyo02.lami.skills.web.ResearchProbeHold
import io.github.ninbyo02.lami.skills.web.ResearchReportStore
import io.github.ninbyo02.lami.skills.web.ResearchRoute
import io.github.ninbyo02.lami.skills.web.ResearchSearchAttempt
import io.github.ninbyo02.lami.skills.web.ResearchSearchPhase
import io.github.ninbyo02.lami.skills.web.ResearchSearchStatus
import io.github.ninbyo02.lami.skills.web.ResearchSourceRole
import io.github.ninbyo02.lami.skills.web.ResearchStop
import io.github.ninbyo02.lami.skills.web.WebResearchOriginal
import io.github.ninbyo02.lami.skills.web.WebResearchRead
import io.github.ninbyo02.lami.skills.web.assessResearchProbe
import io.github.ninbyo02.lami.skills.web.localResearchCommand
import io.github.ninbyo02.lami.skills.web.parseDuckDuckGoSnapshot
import io.github.ninbyo02.lami.skills.web.parseResearchCrossref
import io.github.ninbyo02.lami.skills.web.parseResearchFinding
import io.github.ninbyo02.lami.skills.web.researchExcerpts
import io.github.ninbyo02.lami.skills.web.researchUrlKey
import io.github.ninbyo02.lami.skills.web.webResearchPageLines
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LocalResearchTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun saturationUsesOnlyPriorCandidatesAndCollapsesOverlappingAliases() {
        val prior = (1..6).map { candidate(it).url }.mapNotNull(::researchUrlKey).toSet()
        val web = attempt(1, ResearchRoute.WEB, (1..7).map(::candidate))
        val sameAsFirst = ResearchCandidate(
            "DOI", "https://doi.org/10.1234/example", listOf("https://example.org/1/?utm_source=search#read"),
        )
        val crossref = attempt(2, ResearchRoute.SCHOLARLY, listOf(sameAsFirst, candidate(8)))
        val result = assessResearchProbe(prior, listOf(web, crossref), emptyList())
        assertEquals(8, result.hits.size)
        assertEquals(6, result.knownHits)
        assertTrue(result.saturated)
        assertEquals(setOf(ResearchRoute.WEB, ResearchRoute.SCHOLARLY), result.hits.single { sameAsFirst.url in it.urls }.routes)

        val oneRoute = assessResearchProbe(prior, listOf(web, crossref.copy(status = ResearchSearchStatus.FAILED)), listOf("Android"))
        assertEquals(listOf(ResearchProbeHold.SINGLE_ROUTE, ResearchProbeHold.INSUFFICIENT_SAMPLE, ResearchProbeHold.OPEN_ISSUES), oneRoute.holds)
        val empty = assessResearchProbe(
            prior, listOf(web.copy(hits = web.hits + candidate(8)), crossref.copy(status = ResearchSearchStatus.EMPTY, hits = emptyList())),
            emptyList(),
        )
        assertTrue(empty.saturated)
        assertEquals(listOf(ResearchProbeHold.BELOW_THRESHOLD), assessResearchProbe(
            prior - researchUrlKey(candidate(6).url)!!, listOf(web, crossref), emptyList(),
        ).holds)
    }

    @Test fun recordsEverySearchAndExportsQuotesThatMatchTheSavedSource() = runBlocking {
        val calls = mutableListOf<Pair<ResearchRoute, String>>()
        val text = "日本語の音声認識を Android 上でオフライン実行できます。"
        val research = LocalResearch(
            generate = { prompt ->
                if (prompt.startsWith("Plan web searches")) plan else
                    """{"complete":true,"summary":"Android でオフライン実行に対応。","quotes":[{"source":"S1","role":"DEVELOPER","quote":"$text"}]}"""
            },
            search = { route, query ->
                calls += route to query
                if (route == ResearchRoute.WEB) (1..8).map(::candidate) else emptyList()
            },
            read = { url -> WebResearchRead.Read(WebResearchOriginal(url, listOf("製品ドキュメント", text))) },
        )
        val run = research.run("Android 日本語 ASR <script>")
        assertEquals(listOf("web initial site:example.org", "paper initial", "web probe", "paper probe"), calls.map { it.second })
        assertEquals(calls, run.searches.map { it.route to it.query })
        assertEquals(listOf(ResearchSearchStatus.HITS, ResearchSearchStatus.EMPTY, ResearchSearchStatus.HITS, ResearchSearchStatus.EMPTY),
            run.searches.map(ResearchSearchAttempt::status))
        assertEquals(ResearchStop.SATURATED, run.stop)
        assertEquals(8, run.probe?.knownHits)
        assertEquals(8, run.probe?.hits?.size)
        assertEquals(1, run.quoteCount)
        val store = ResearchReportStore(folder.root.resolve("research"))
        val saved = store.save(run)
        assertEquals(saved, store.latest())
        assertEquals(4, saved.searches)
        assertEquals(0, saved.unresolved)
        val zip = ByteArrayOutputStream().also(saved::writeZip)
        val entries = ZipInputStream(ByteArrayInputStream(zip.toByteArray())).use { input ->
            buildMap {
                while (true) {
                    val entry = input.nextEntry ?: break
                    put(entry.name, input.readBytes().toString(Charsets.UTF_8))
                }
            }
        }
        val html = entries.getValue("report.html")
        assertTrue(html.contains("&lt;script&gt;"))
        assertFalse(html.contains("<script>"))
        assertTrue(html.contains("8 件中 8 件が既知"))
        val log = JSONObject(entries.getValue("search-log.json"))
        assertEquals(saved.searches, log.getJSONArray("searches").length())
        val quote = log.getJSONArray("findings").getJSONObject(0).getJSONArray("quotes").getJSONObject(0)
        val source = entries.getValue("sources/${quote.getString("document")}.txt").lines()
        assertTrue(source[quote.getInt("line") - 1].contains(quote.getString("text")))
    }

    @Test fun unverifiedQuoteAndFailedSearchCannotCloseAnIssue() = runBlocking {
        val run = LocalResearch(
            generate = { prompt ->
                if (prompt.startsWith("Plan web searches")) plan else
                    """{"complete":true,"summary":"測定値は100%です。","quotes":[{"source":"S1","role":"AUTHOR","quote":"The accuracy was 100 percent"}]}"""
            },
            search = { route, _ -> if (route == ResearchRoute.WEB) (1..8).map(::candidate) else error("offline") },
            read = { url -> WebResearchRead.Read(WebResearchOriginal(url, listOf("This is the real body, with no accuracy figure."))) },
        ).run("音声認識の比較")
        assertEquals(ResearchStop.SEARCH_BUDGET, run.stop)
        assertEquals(2, run.searches.count { it.status == ResearchSearchStatus.FAILED })
        assertEquals(0, run.quoteCount)
        assertEquals(listOf("Android 対応"), run.unresolvedIssues)
        assertEquals(listOf(ResearchProbeHold.SINGLE_ROUTE, ResearchProbeHold.OPEN_ISSUES), run.probe?.holds)
    }

    @Test fun developerModelRowsSurviveMissingModelQuotesAndKeepTheProbeOpen() = runBlocking {
        val urls = listOf("https://example.org/whisper", "https://example.org/sherpa", "https://example.org/vosk")
        val expected = listOf(
            "base 142 MiB ~388 MB",
            "sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01 (Japanese, 日语)",
            "vosk-model-small-ja-0.22 48M 9.52(csj CER) Apache 2.0",
        )
        val distracting = List(8) { "Run whisper.cpp multilingual base ggml-base.bin on Android in command example ${it + 1}." }
        val sources = listOf(
            distracting + listOf("Model Disk Mem", "tiny 75 MiB ~273 MB", expected[0], "base.en 142 MiB ~388 MB"),
            listOf(expected[1], "Download the model"),
            listOf(
                "vosk-model-small-cn-0.22 42M Lightweight model for Android and RPi Apache 2.0",
                expected[2],
                "Apache-2.0 applies to the published weights.",
            ),
        )
        val prompts = mutableListOf<String>()
        val research = LocalResearch(
            generate = { prompt ->
                if (prompt.startsWith("Plan web searches")) """
                    {"issues":[
                      {"question":"whisper.cpp multilingual base ggml-base.bin のモデルサイズ","web":"whisper.cpp base Android","paper":"whisper evaluation","developer":"${urls[0]}"},
                      {"question":"sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01 のモデルサイズ","web":"sherpa zipformer","paper":"sherpa evaluation","developer":"${urls[1]}"},
                      {"question":"vosk-model-small-ja-0.22 のモデルサイズ","web":"vosk Japanese","paper":"vosk evaluation","developer":"${urls[2]}"}],
                    "probe_web":"android asr documentation","probe_paper":"android asr benchmarks"}
                """.trimIndent() else {
                    prompts += prompt
                    """{"complete":true,"summary":"","quotes":[]}"""
                }
            },
            search = { route, query ->
                when {
                    route == ResearchRoute.SCHOLARLY -> emptyList()
                    query.startsWith("whisper") -> listOf(ResearchCandidate("Whisper", urls[0]))
                    query.startsWith("sherpa") -> listOf(ResearchCandidate("Sherpa", urls[1]))
                    query.startsWith("vosk") -> listOf(ResearchCandidate("Vosk", urls[2]))
                    else -> urls.map { ResearchCandidate("Model docs", it) }
                }
            },
            read = { url -> WebResearchRead.Read(WebResearchOriginal(url, sources[urls.indexOf(url)])) },
        )

        val run = research.run("Android 用の日本語音声認識モデルを比較")
        assertEquals(8, run.searches.size)
        assertEquals(listOf(7, 8), run.probe?.searches)
        assertEquals(3, run.probe?.knownHits)
        assertEquals(listOf(ResearchProbeHold.INSUFFICIENT_SAMPLE, ResearchProbeHold.OPEN_ISSUES), run.probe?.holds)
        assertEquals(3, run.unresolvedIssues.size)
        assertEquals(expected, run.findings.values.map { it.quotes.single().text })
        run.findings.values.forEach { finding ->
            val quote = finding.quotes.single()
            assertTrue(quote.fromModelRow)
            assertEquals(ResearchSourceRole.DEVELOPER, quote.role)
            assertEquals(quote.text, run.documents.single { it.id == quote.documentId }.original.lines[quote.line - 1])
        }
        expected.forEachIndexed { index, row -> assertTrue(prompts[index].contains(row)) }
        assertTrue(prompts.first().contains("Model Disk Mem"))
        assertFalse(prompts.last().contains("vosk-model-small-cn-0.22"))
        assertTrue(prompts.last().contains("Apache-2.0 applies to the published weights."))
        val saved = ResearchReportStore(folder.root.resolve("model-rows")).save(run)
        val logged = JSONObject(saved.directory.resolve("search-log.json").readText())
        val quote = logged.getJSONArray("findings").getJSONObject(0).getJSONArray("quotes").getJSONObject(0)
        assertTrue(quote.getBoolean("matched_model_row"))
        assertTrue(saved.report.readText().contains(expected[0]))
    }

    @Test fun unrelatedRowsAndUnscopedPagesCannotProvideAnAutomaticDeveloperQuote() {
        val scope = "https://example.org/official".toHttpUrl()
        val issue = ResearchIssue("ggml-base.bin base の容量", "ggml-base.bin base", "performance", scope)
        val official = ResearchDocument(
            "S1", "Model documentation",
            WebResearchOriginal(scope.toString(), listOf("Model Disk Mem", "base.en 142 MiB ~388 MB", "Example", "base 100 MiB in unrelated text")),
            Instant.EPOCH, developerScope = scope,
        )
        val other = ResearchDocument(
            "S2", "Unofficial table",
            WebResearchOriginal("https://example.org/other", listOf("Model Disk Mem", "base 142 MiB ~388 MB")),
            Instant.EPOCH,
        )
        assertTrue(researchExcerpts(issue, listOf(official, other)).none { it.developerQuote != null })
    }

    @Test fun attributionAndPlatformEvidenceAreRequiredEvenWhenTheModelMarksComplete() {
        val text = "A model for automatic speech recognition can be run from Python."
        val issue = ResearchIssue("Android 対応", "web", "paper")
        val blog = ResearchDocument(
            "S1", "Third-party guide", WebResearchOriginal("https://example.org/blog", listOf(text)), Instant.EPOCH,
        )
        val output = JSONObject(
            """{"complete":true,"summary":"確認済み。","quotes":[{"source":"S1","role":"AUTHOR","quote":"$text"}]}""",
        )
        val fromBlog = parseResearchFinding(output, issue, listOf(ResearchExcerpt(blog, listOf(1 to text))))!!
        assertEquals(ResearchSourceRole.SECONDARY, fromBlog.quotes.single().role)
        assertNull(fromBlog.summary)
        assertFalse(fromBlog.covered)
        val scoped = blog.copy(developerScope = "https://example.org/blog".toHttpUrl())
        output.getJSONArray("quotes").getJSONObject(0).put("role", "DEVELOPER")
        val withoutAndroid = parseResearchFinding(output, issue, listOf(ResearchExcerpt(scoped, listOf(1 to text))))!!
        assertEquals(ResearchSourceRole.DEVELOPER, withoutAndroid.quotes.single().role)
        assertFalse(withoutAndroid.covered)
        assertFalse(parseResearchFinding(
            output, issue.copy(question = "日本語モデルの測定"), listOf(ResearchExcerpt(scoped, listOf(1 to text))),
            "Android 向け日本語モデルの比較",
        )!!.covered)
    }

    @Test fun copiedPlanPlaceholdersFallBackToTheOriginalTopic() = runBlocking {
        val topic = "Android 用の日本語音声認識モデル"
        val run = LocalResearch(
            generate = {
                """{"issues":[{"question":"確認事項","web":"search terms","paper":"search terms"}],
                    "probe_web":"検索語","probe_paper":"search terms"}"""
            },
            search = { _, _ -> emptyList() },
        ).run(topic)
        assertEquals(1, run.modelFailures)
        assertEquals(listOf(topic), run.unresolvedIssues)
        assertEquals(4, run.searches.size)
        assertTrue(run.searches.all { topic in it.query })
    }

    @Test fun cancellationStopsBeforeTheNextProviderAndBeforeReading() = runBlocking {
        val calls = mutableListOf<ResearchRoute>()
        try {
            LocalResearch(
                generate = { plan },
                search = { route, _ -> calls += route; throw CancellationException("stopped") },
                read = { error("read after cancellation") },
            ).run("調査の依頼")
            fail("Cancellation was swallowed")
        } catch (_: CancellationException) {
            assertEquals(listOf(ResearchRoute.WEB), calls)
        }
    }

    @Test fun onlyAnExplicitEmptyReplyCountsAsAnsweredAndResearchKeepsAllEightHits() {
        val rows = (1..8).joinToString(",") { """{"title":"資料$it","url":"https://example.org/$it"}""" }
        assertEquals(3, parseDuckDuckGoSnapshot("topic", """{"results":[$rows]}""")?.hits?.size)
        assertEquals(8, parseDuckDuckGoSnapshot("topic", """{"results":[$rows]}""", 8, true)?.hits?.size)
        assertNull(parseDuckDuckGoSnapshot("topic", """{"results":[]}""", 8, true))
        assertEquals(emptyList<Any>(), parseDuckDuckGoSnapshot("topic", """{"noResults":true,"results":[]}""", 8, true)?.hits)
        assertEquals("https://doi.org/10.1234/x", parseResearchCrossref(
            """{"status":"ok","message":{"items":[{"DOI":"10.1234/x","title":["Paper"]}]}}""",
        ).single().url)
    }

    @Test fun excerptsHaveStableLinesAndIgnoreSearchOrNavigationBoilerplate() {
        val lines = webResearchPageLines(
            "<main><nav>menu</nav><article><h1>Original</h1><p>This source describes the measurement &amp; test conditions.</p>" +
                "<ul><li><p>Second line</p></li></ul><script>ignore</script></article></main>", true,
        )
        assertEquals(listOf("Original", "This source describes the measurement & test conditions.", "Second line"), lines)
        assertEquals("", localResearchCommand("/imozuru"))
        assertEquals("Android 日本語", localResearchCommand("\$imozuru   Android 日本語"))
        assertNull(localResearchCommand("/imozuru-new"))
    }

    @Test fun nestedDocumentationIndexKeepsEachModelOnItsOwnLine() {
        val body = "<main><ul><li>Offline speech models<ul>" +
            "<li><a>model-en</a><ul><li>Download the English model</li></ul></li>" +
            "<li><a>sherpa-onnx-zipformer-ja</a> Japanese model</li></ul></li></ul></main>"
        assertEquals(listOf("Offline speech models", "model-en", "Download the English model",
            "sherpa-onnx-zipformer-ja Japanese model"), webResearchPageLines(body, true))
    }

    private fun candidate(number: Int) = ResearchCandidate("資料 <$number>", "https://example.org/$number")

    private fun attempt(number: Int, route: ResearchRoute, hits: List<ResearchCandidate>) = ResearchSearchAttempt(
        number, ResearchSearchPhase.PROBE, route, "probe", Instant.EPOCH, ResearchSearchStatus.HITS, hits,
    )

    private val plan = """
        {"issues":[{"question":"Android 対応","web":"web initial","paper":"paper initial","developer":"https://example.org"}],
        "probe_web":"web probe","probe_paper":"paper probe"}
    """.trimIndent()
}
