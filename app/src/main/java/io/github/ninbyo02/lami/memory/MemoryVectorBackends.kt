package io.github.ninbyo02.lami.memory

import io.github.ninbyo02.lami.memory.core.exactTopK
import java.util.PriorityQueue
import kotlin.random.Random

/** Exact bounded selection candidate. No native dependency or change to score semantics. */
internal class TopKMemoryVectorIndex(
    override val scope: MemoryIndexScope,
    override val space: MemoryEmbeddingSpace,
    private val capacity: Int = 4096,
) : MemoryVectorIndex {
    init { require(capacity in 1..4096) }
    private var rows: List<MemoryVectorEntry> = emptyList()
    @Synchronized override fun replace(entries: List<MemoryVectorEntry>) {
        val next = entries.toList()
        validateVectorPartition(next, scope, space, capacity)
        rows = next
    }
    @Synchronized override fun search(query: MemoryEmbedding, limit: Int): List<MemoryVectorHit> {
        require(query.space == space && limit in 1..capacity)
        return exactTopK(rows, query, limit)
    }
    @Synchronized override fun clear() { rows = emptyList() }
}

private fun validateVectorPartition(entries: List<MemoryVectorEntry>, scope: MemoryIndexScope,
    space: MemoryEmbeddingSpace, capacity: Int) {
    require(entries.size <= capacity &&
        entries.all { it.ref.scope == scope && it.embedding.space == space } &&
        entries.map { it.ref.id }.toSet().size == entries.size)
}

/** Evaluation-only multi-layer proximity graph. Deterministic insertion and bounded search.
 * Construction uses exact nearest existing nodes at each level (not optimized HNSW construction);
 * query uses greedy upper layers and ef-bounded best-first exploration at level zero.
 * No persistence, production selection or recall guarantee.
 */
internal class ExperimentalHnswMemoryVectorIndex(
    override val scope: MemoryIndexScope,
    override val space: MemoryEmbeddingSpace,
    private val capacity: Int = 1024,
    private val m: Int = 12,
    private val efSearch: Int = 64,
    private val seed: Int = 20261225,
) : MemoryVectorIndex {
    init { require(capacity in 1..4096 && m in 2..32 && efSearch in m..4096) }

    private data class Node(val entry: MemoryVectorEntry, val links: List<MutableSet<Int>>)
    private var graph: List<Node> = emptyList()
    private var entryPoint = -1
    private val ordering = compareByDescending<MemoryVectorHit> { it.cosine }.thenBy { it.ref.id }

    @Synchronized override fun replace(entries: List<MemoryVectorEntry>) {
        val snapshot = entries.toList().sortedBy { it.ref.id }
        validateVectorPartition(snapshot, scope, space, capacity)
        val rng = Random(seed)
        val next = ArrayList<Node>()
        var entry = -1
        fun compareFrom(origin: Int) = compareByDescending<Int> {
            next[origin].entry.embedding.cosine(next[it].entry.embedding)
        }.thenBy { next[it].entry.ref.id }
        for (row in snapshot) {
            var level = 0
            while (level < 12 && rng.nextInt(m) == 0) level++
            val index = next.size
            val node = Node(row, List(level + 1) { linkedSetOf() })
            next.add(node)
            for (layer in 0..level) {
                val neighbors = (0 until index).filter { next[it].links.size > layer }
                    .sortedWith(compareFrom(index)).take(m)
                for (other in neighbors) {
                    node.links[layer].add(other)
                    val links = next[other].links[layer]
                    links.add(index)
                    if (links.size > m) {
                        val keep = links.sortedWith(compareFrom(other)).take(m).toSet()
                        links.retainAll(keep)
                    }
                }
            }
            if (entry < 0 || node.links.size > next[entry].links.size) entry = index
        }
        graph = next
        entryPoint = entry
    }

    @Synchronized override fun search(query: MemoryEmbedding, limit: Int): List<MemoryVectorHit> {
        require(query.space == space && limit in 1..capacity)
        if (entryPoint < 0) return emptyList()
        val scores = mutableMapOf<Int, Double>()
        fun score(index: Int) = scores.getOrPut(index) { query.cosine(graph[index].entry.embedding) }
        val bestFirst = compareByDescending<Int> { score(it) }.thenBy { graph[it].entry.ref.id }
        var current = entryPoint
        for (layer in graph[current].links.lastIndex downTo 1) {
            while (true) {
                val better = graph[current].links[layer].minWithOrNull(bestFirst) ?: break
                if (bestFirst.compare(better, current) >= 0) break
                current = better
            }
        }
        val ef = maxOf(limit, efSearch).coerceAtMost(graph.size)
        val candidates = PriorityQueue(bestFirst)
        val best = PriorityQueue(bestFirst.reversed())
        val visited = hashSetOf(current)
        candidates.add(current); best.add(current)
        while (candidates.isNotEmpty()) {
            val candidate = candidates.remove()
            if (best.size >= ef && bestFirst.compare(candidate, best.peek()) > 0) break
            for (neighbor in graph[candidate].links[0]) {
                if (!visited.add(neighbor)) continue
                if (best.size < ef || bestFirst.compare(neighbor, best.peek()) < 0) {
                    candidates.add(neighbor); best.add(neighbor)
                    if (best.size > ef) best.remove()
                }
            }
        }
        return best.map { MemoryVectorHit(graph[it].entry.ref, score(it)) }.sortedWith(ordering).take(limit)
    }

    @Synchronized override fun clear() { graph = emptyList(); entryPoint = -1 }
}
