package io.github.ninbyo02.lami.skills.web

import android.content.Context
import io.github.ninbyo02.lami.skills.AgentSkillDefinition
import io.github.ninbyo02.lami.skills.BundledAgentSkills
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/** The same shipped instructions and native tools are used for every inference provider. */
internal data class WebSearchSkill(val definition: AgentSkillDefinition) {
    init { require(definition.name == "web-search" && definition.body.isNotBlank()) }
    val instructions: String get() = definition.body
    val version: String? get() = definition.metadata["version"]

    companion object {
        fun load(context: Context): WebSearchSkill {
            val assets = BundledAgentSkills(context)
            val definition = assets.load("web-search")
            assets.readReference("web-search", "references/android.md")
            return WebSearchSkill(definition)
        }
    }
}

/** web_search is hosted by the visible WebView; web_extract runs after its release. */
internal class WebSearchTools(
    private val reader: WebSearchPageReader,
    private val loadSkill: () -> WebSearchSkill,
) {
    fun prepare(request: WebSearchRequest): WebSearchSkill {
        require(webSearchQueryProblem(request) == null)
        return loadSkill()
    }

    suspend fun extract(snapshot: WebSearchSnapshot, skill: WebSearchSkill, question: String = snapshot.query): WebSearchContext = coroutineScope {
        val sources = snapshot.hits.take(WEB_SEARCH_MAX_RESULTS).map { hit ->
            async {
                try {
                    withTimeoutOrNull(4_500) { reader.read(hit, snapshot.query) }
                        ?: WebSearchSource(hit, bodyStatus = WebSearchBodyStatus.UNAVAILABLE)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { WebSearchSource(hit, bodyStatus = WebSearchBodyStatus.UNAVAILABLE) }
            }
        }.awaitAll()
        WebSearchContext(snapshot, sources, skill, webSearchNeedsFreshness(question) || webSearchNeedsFreshness(snapshot.query))
    }
}
