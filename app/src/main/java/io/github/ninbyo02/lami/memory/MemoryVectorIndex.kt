package io.github.ninbyo02.lami.memory

internal typealias MemoryEmbeddingSpace = io.github.ninbyo02.lami.memory.core.MemoryEmbeddingSpace
internal typealias LocalMemoryEmbeddingProvider = io.github.ninbyo02.lami.memory.core.LocalMemoryEmbeddingProvider
internal typealias MemoryEmbedding = io.github.ninbyo02.lami.memory.core.MemoryEmbedding
internal typealias MemoryIndexScope = io.github.ninbyo02.lami.memory.core.MemoryIndexScope
internal typealias MemoryRecordRef = io.github.ninbyo02.lami.memory.core.MemoryRecordRef
internal typealias MemoryVectorEntry = io.github.ninbyo02.lami.memory.core.MemoryVectorEntry
internal typealias MemoryVectorHit = io.github.ninbyo02.lami.memory.core.MemoryVectorHit

/**
 * Derived local index port. Replace a complete bounded partition atomically; clear on forget or
 * invalidation. A query result is merely a candidate. Retrieval must re-read the Primary Store,
 * compare reference revision, and recheck approval, lifecycle, source, sensitivity and scope.
 * Never index the LIR-05 personal-intent subtype, credentials, raw audio, rejected or unapproved
 * candidates. No persistent index, server access, real-model calls or context injection yet.
 */
internal interface MemoryVectorIndex {
    val scope: MemoryIndexScope
    val space: MemoryEmbeddingSpace
    fun replace(entries: List<MemoryVectorEntry>)
    fun search(query: MemoryEmbedding, limit: Int): List<MemoryVectorHit>
    fun clear()
}

/** Exact, deterministic, in-process reference for synthetic/backend contract fixtures only. */
internal class ExactMemoryVectorIndex(
    override val scope: MemoryIndexScope,
    override val space: MemoryEmbeddingSpace,
    private val capacity: Int = 1024,
) : MemoryVectorIndex {
    init { require(capacity in 1..4096) }
    private var rows: List<MemoryVectorEntry> = emptyList()

    @Synchronized
    override fun replace(entries: List<MemoryVectorEntry>) {
        val snapshot = entries.toList()
        require(snapshot.size <= capacity)
        require(snapshot.all { it.ref.scope == scope && it.embedding.space == space })
        require(snapshot.map { it.ref.id }.toSet().size == snapshot.size)
        rows = snapshot
    }

    @Synchronized
    override fun search(query: MemoryEmbedding, limit: Int): List<MemoryVectorHit> {
        require(query.space == space && limit in 1..capacity)
        return rows.map { MemoryVectorHit(it.ref, query.cosine(it.embedding)) }
            .sortedWith(compareByDescending<MemoryVectorHit> { it.cosine }.thenBy { it.ref.id })
            .take(limit)
    }

    @Synchronized
    override fun clear() { rows = emptyList() }
}
