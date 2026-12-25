package io.github.ninbyo02.lami.memory.core

import kotlin.math.sqrt

/** A change to model weights, tokenization, pooling or preprocessing changes the space. */
data class MemoryEmbeddingSpace(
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
interface LocalMemoryEmbeddingProvider {
    val space: MemoryEmbeddingSpace
    suspend fun embed(text: String): MemoryEmbedding
    suspend fun embedDocument(title: String, content: String): MemoryEmbedding = embed(title + "\n" + content)
    suspend fun embedQuery(query: String): MemoryEmbedding = embed(query)
}

/** Immutable copy. Reject invalid and zero-length-in-norm embeddings before indexing. */
class MemoryEmbedding(val space: MemoryEmbeddingSpace, values: FloatArray) {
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
data class MemoryIndexScope(val profileId: String, val domain: String) {
    init { require(profileId.isNotBlank() && domain.isNotBlank()) }
}

/** Opaque reference only; an index must not act as the authoritative record or approval source. */
data class MemoryRecordRef(
    val scope: MemoryIndexScope,
    val id: String,
    val revision: String,
) {
    init { require(id.isNotBlank() && revision.isNotBlank()) }
}

data class MemoryVectorEntry(val ref: MemoryRecordRef, val embedding: MemoryEmbedding)
data class MemoryVectorHit(val ref: MemoryRecordRef, val cosine: Double)


/** O(n log k) exact selection; no approximation and deterministic tie-break. */
fun exactTopK(entries: List<MemoryVectorEntry>, query: MemoryEmbedding, limit: Int): List<MemoryVectorHit> {
    require(limit > 0)
    val best = compareByDescending<MemoryVectorHit> { it.cosine }.thenBy { it.ref.id }
    val heap = ArrayList<MemoryVectorHit>(minOf(entries.size, limit))
    fun worse(a: MemoryVectorHit, b: MemoryVectorHit) = best.compare(a, b) > 0
    for (entry in entries) {
        val hit = MemoryVectorHit(entry.ref, query.cosine(entry.embedding))
        if (heap.size < limit) {
            heap.add(hit)
            var child = heap.lastIndex
            while (child > 0) {
                val parent = (child - 1) / 2
                if (!worse(heap[child], heap[parent])) break
                val old = heap[parent]; heap[parent] = heap[child]; heap[child] = old
                child = parent
            }
        } else if (best.compare(hit, heap[0]) < 0) {
            heap[0] = hit
            var parent = 0
            while (true) {
                val left = parent * 2 + 1
                if (left >= heap.size) break
                val right = left + 1
                val child = if (right < heap.size && worse(heap[right], heap[left])) right else left
                if (!worse(heap[child], heap[parent])) break
                val old = heap[parent]; heap[parent] = heap[child]; heap[child] = old
                parent = child
            }
        }
    }
    return heap.sortedWith(best)
}
