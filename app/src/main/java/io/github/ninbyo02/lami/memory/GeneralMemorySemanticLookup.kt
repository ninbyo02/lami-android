package io.github.ninbyo02.lami.memory

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A verified in-process device runtime adapter must supply this contract; no HTTP/provider fallback.
 * The Android composition root intentionally has no implementation until model/SDK device gates pass.
 */
internal interface VerifiedDeviceEmbeddingRuntime {
    val modelSha256: String
    val pipelineRevision: String
    suspend fun encode(prefixedText: String): FloatArray
}

/** EmbeddingGemma retrieval roles are distinct. Never use chat generation or generic remote API. */
internal class GemmaRetrievalEmbeddingProvider(
    private val runtime: VerifiedDeviceEmbeddingRuntime,
    acceptedSha256: String,
) : LocalMemoryEmbeddingProvider {
    init {
        require(acceptedSha256.matches(Regex("[a-f0-9]{64}")) &&
            runtime.modelSha256 == acceptedSha256 && runtime.pipelineRevision.isNotBlank())
    }
    override val space = MemoryEmbeddingSpace(
        "google/embeddinggemma-300m", acceptedSha256,
        "retrieval-roles-v1/" + runtime.pipelineRevision, 768,
    )
    override suspend fun embed(text: String): MemoryEmbedding =
        error("EmbeddingGemma retrieval needs an explicit document or query role")
    private suspend fun encode(text: String): MemoryEmbedding {
        require(runtime.modelSha256 == space.modelRevision &&
            "retrieval-roles-v1/" + runtime.pipelineRevision == space.pipelineRevision)
        val output = runtime.encode(text)
        require(runtime.modelSha256 == space.modelRevision &&
            "retrieval-roles-v1/" + runtime.pipelineRevision == space.pipelineRevision)
        return MemoryEmbedding(space, output)
    }
    override suspend fun embedDocument(title: String, content: String): MemoryEmbedding {
        require(generalMemoryDraft(title, content) == GeneralMemoryDraft(title, content))
        return encode("title: $title | text: $content")
    }
    override suspend fun embedQuery(query: String): MemoryEmbedding {
        require(generalMemoryDraft("query", query)?.content == query && query.length <= 160)
        return encode("task: search result | query: $query")
    }
}

/** Ephemeral, local-only candidate generation. Manager rechecks the authoritative record after
 * suspending inference. The index is cleared on success, error or cancellation.
 * No automatic invocation; no production runtime/provider configured in this phase.
 */
internal class GeneralMemorySemanticLookup(
    private val provider: LocalMemoryEmbeddingProvider,
    private val newIndex: (MemoryIndexScope, MemoryEmbeddingSpace) -> MemoryVectorIndex =
        { scope, space -> TopKMemoryVectorIndex(scope, space, GENERAL_MEMORY_MAX) },
) {
    suspend fun candidates(profile: String, snapshot: List<GeneralMemoryRecord>, query: String,
        limit: Int, stillCurrent: () -> Boolean): List<MemoryRecordRef> {
        require(profile == INTENT_MEMORY_LOCAL_PROFILE && limit in 1..minOf(30, GENERAL_MEMORY_MAX))
        requireGeneralMemoryRecords(profile, snapshot)
        val scope = MemoryIndexScope(profile, "PERSONAL")
        val space = provider.space
        val index = newIndex(scope, space)
        require(index.scope == scope && index.space == space)
        try {
            val entries = mutableListOf<MemoryVectorEntry>()
            for (record in snapshot) {
                currentCoroutineContext().ensureActive()
                check(stillCurrent() && provider.space == space)
                require(record.lifecycle == GeneralMemoryLifecycle.ACTIVE)
                val vector = provider.embedDocument(record.title, record.content)
                require(vector.space == space)
                entries.add(MemoryVectorEntry(MemoryRecordRef(scope, record.id, record.revision.toString()), vector))
            }
            currentCoroutineContext().ensureActive()
            check(stillCurrent() && provider.space == space)
            index.replace(entries)
            val q = provider.embedQuery(query)
            require(q.space == space && provider.space == space)
            currentCoroutineContext().ensureActive()
            check(stillCurrent())
            val allowed = entries.map { it.ref }.toSet()
            return index.search(q, limit).filter { it.ref in allowed && it.cosine.isFinite() &&
                it.cosine in -1.0..1.0 }.map { it.ref }.distinct().take(limit)
        } finally { index.clear() }
    }
}
