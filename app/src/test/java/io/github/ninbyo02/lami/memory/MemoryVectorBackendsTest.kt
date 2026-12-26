package io.github.ninbyo02.lami.memory

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class MemoryVectorBackendsTest {
    private val scope = MemoryIndexScope("local", "fixture")
    private val space = MemoryEmbeddingSpace("synthetic", "weights1", "pipeline1", 32)
    private val random = Random(20261225)
    private fun vector() = MemoryEmbedding(space, FloatArray(space.dimensions) { random.nextFloat() * 2 - 1 })
    private fun records(n: Int) = List(n) { MemoryVectorEntry(MemoryRecordRef(scope, "fixture-$it", "1"), vector()) }

    @Test fun boundedExactSelectionMatchesFullSortIncludingTies() {
        val fixture = records(128)
        val rows = fixture + fixture.first().copy(ref = MemoryRecordRef(scope, "a", "1"))
        val exact = ExactMemoryVectorIndex(scope, space)
        val heap = TopKMemoryVectorIndex(scope, space)
        exact.replace(rows); heap.replace(rows)
        for (query in listOf(rows.first().embedding, vector(), vector())) {
            for (k in listOf(1, 5, 30, rows.size, rows.size + 1))
                assertEquals(exact.search(query,k), heap.search(query,k))
        }
        assertThrows(IllegalArgumentException::class.java) { heap.replace(rows + rows.first()) }
        assertEquals(exact.search(rows.first().embedding,5), heap.search(rows.first().embedding,5))
        heap.clear()
        assertTrue(heap.search(vector(),5).isEmpty())
    }

    @Test fun graphEvaluationReportsRecallAndNeverReturnsReplacedOrForeignReferences() {
        val rows = records(256)
        val exact = ExactMemoryVectorIndex(scope, space)
        val hnsw = ExperimentalHnswMemoryVectorIndex(scope, space)
        exact.replace(rows)
        val heap = TopKMemoryVectorIndex(scope,space)
        heap.replace(rows)
        val buildStart = System.nanoTime(); hnsw.replace(rows)
        val buildMs = (System.nanoTime()-buildStart)/1e6
        val exactTimes = mutableListOf<Double>()
        val heapTimes = mutableListOf<Double>()
        val graphTimes = mutableListOf<Double>()
        var recall = 0.0
        for (i in 0 until 20) {
            val q = vector()
            val start = System.nanoTime()
            val full = exact.search(q,10)
            exactTimes.add((System.nanoTime()-start)/1e6)
            val heapStart = System.nanoTime()
            val selected = heap.search(q,10)
            heapTimes.add((System.nanoTime()-heapStart)/1e6)
            assertEquals(full,selected)
            val truth = full.map { it.ref }.toSet()
            val graphStart = System.nanoTime()
            val got = hnsw.search(q,10).map { it.ref }.toSet()
            graphTimes.add((System.nanoTime()-graphStart)/1e6)
            recall += truth.intersect(got).size / 10.0
            assertTrue(got.all { it.scope == scope })
        }
        // Limited deterministic synthetic fixture; not a production threshold or device benchmark.
        fun p50(values: List<Double>) = values.sorted()[values.size/2]
        println("Synthetic 256 rows/32d HNSW recall@10=" + recall/20 +
            " buildMs=" + buildMs + " fullSortP50=" + p50(exactTimes) +
            " topKHeapP50=" + p50(heapTimes) + " graphP50=" + p50(graphTimes))
        assertTrue(recall / 20 >= 0.8)
        val next = rows.take(20).map { it.copy(ref=it.ref.copy(revision="2")) }
        hnsw.replace(next)
        assertTrue(hnsw.search(vector(),10).all { it.ref.revision == "2" })
        assertThrows(IllegalArgumentException::class.java) {
            hnsw.replace(listOf(next.first().copy(ref=next.first().ref.copy(scope=scope.copy(profileId="other")))))
        }
        assertTrue(hnsw.search(vector(),10).all { it.ref.revision == "2" })
        hnsw.clear()
        assertTrue(hnsw.search(vector(),10).isEmpty())
    }
}
