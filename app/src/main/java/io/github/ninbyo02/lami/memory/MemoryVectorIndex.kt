package io.github.ninbyo02.lami.memory

import kotlin.math.sqrt

/** A change to model weights, tokenization, pooling or preprocessing changes the space. */
internal data class MemoryEmbeddingSpace(
    val modelId: String,
    val modelRevision: String,
    val pipelineRevision: String,
    val dimensions: Int,
) {
    init {
        require(modelId.isNotBlank() && modelRevision.isNotBlank() && pipelineRevision.isNotBlank())
        require(dimensions in 1..4096)
    }
}

/** Only a locally configured provider may implement this port. The caller owns consent and scope. */
internal interface LocalMemoryEmbeddingProvider {
    val space: MemoryEmbeddingSpace
    suspend fun embed(text: String): MemoryEmbedding
}

/** Immutable copy. Reject invalid and zero-length-in-norm embeddings before indexing. */
internal class MemoryEmbedding(val space: MemoryEmbeddingSpace, values: FloatArray) {
    private val unit: DoubleArray

    init {
        require(values.size == space.dimensions && values.all { it.isFinite() })
        val norm = sqrt(values.sumOf { it.toDouble() * it.toDouble() })
        require(norm.isFinite() && norm > 0.0)
        unit = DoubleArray(values.size) { values[it].toDouble() / norm }
    }

    fun cosine(other: MemoryEmbedding): Double {
        require(space == other.space)
        return unit.indices.sumOf { unit[it] * other.unit[it] }.coerceIn(-1.0, 1.0)
    }
}

/** Index instances are partitioned by both profile and memory domain. */
internal data class MemoryIndexScope(val profileId: String, val domain: String) {
    init { require(profileId.isNotBlank() && domain.isNotBlank()) }
}

/** Opaque reference only; an index must not act as the authoritative record or approval source. */
internal data class MemoryRecordRef(
    val scope: MemoryIndexScope,
    val id: String,
    val revision: String,
) {
    init { require(id.isNotBlank() && revision.isNotBlank()) }
}

internal data class MemoryVectorEntry(val ref: MemoryRecordRef, val embedding: MemoryEmbedding)
internal data class MemoryVectorHit(val ref: MemoryRecordRef, val cosine: Double)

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
