package io.github.ninbyo02.lami.memory

import org.junit.Assert.*
import org.junit.Test

class MemoryVectorIndexTest {
    private val scope = MemoryIndexScope("local", "fixture")
    private val space = MemoryEmbeddingSpace("synthetic", "weights1", "pipeline1", 2)
    private fun vector(x: Float, y: Float) = MemoryEmbedding(space, floatArrayOf(x, y))
    private fun entry(id: String, x: Float, y: Float, revision: String = "r1") =
        MemoryVectorEntry(MemoryRecordRef(scope, id, revision), vector(x, y))

    @Test fun exactCosineRankingIsDeterministicAndBounded() {
        val index = ExactMemoryVectorIndex(scope, space, 4)
        index.replace(listOf(entry("b", 2f, 0f), entry("z", -1f, 0f), entry("a", 1f, 0f), entry("c", 0f, 1f)))
        val hits = index.search(vector(3f, 0f), 2)
        assertEquals(listOf("a", "b"), hits.map { it.ref.id })
        assertEquals(1.0, hits.first().cosine, 1e-9)
        assertEquals("r1", hits.first().ref.revision)
    }

    @Test fun wrongProfileModelPipelineDimensionAndNonfiniteAreRejected() {
        val index = ExactMemoryVectorIndex(scope, space, 2)
        val original = entry("a", 1f, 0f)
        index.replace(listOf(original))
        val wrongScope = original.copy(ref = original.ref.copy(scope = scope.copy(profileId = "other")))
        assertThrows(IllegalArgumentException::class.java) { index.replace(listOf(wrongScope)) }
        assertThrows(IllegalArgumentException::class.java) { index.search(MemoryEmbedding(space.copy(modelRevision = "weights2"), floatArrayOf(1f, 0f)), 1) }
        assertThrows(IllegalArgumentException::class.java) { index.search(MemoryEmbedding(space.copy(pipelineRevision = "pipeline2"), floatArrayOf(1f, 0f)), 1) }
        assertThrows(IllegalArgumentException::class.java) { MemoryEmbedding(space, floatArrayOf(1f)) }
        assertThrows(IllegalArgumentException::class.java) { MemoryEmbedding(space, floatArrayOf(Float.NaN, 1f)) }
        assertThrows(IllegalArgumentException::class.java) { MemoryEmbedding(space, floatArrayOf(0f, 0f)) }
        assertThrows(IllegalArgumentException::class.java) { index.replace(listOf(original, original)) }
        assertThrows(IllegalArgumentException::class.java) { index.search(vector(1f, 0f), 0) }
        assertEquals(listOf(original.ref), index.search(vector(1f, 0f), 1).map { it.ref })
    }

    @Test fun replacementClearAndCopyDoNotReturnObsoleteRefs() {
        val index = ExactMemoryVectorIndex(scope, space)
        val values = floatArrayOf(1f, 0f)
        val original = MemoryVectorEntry(MemoryRecordRef(scope, "a", "r1"), MemoryEmbedding(space, values))
        val input = mutableListOf(original)
        index.replace(input)
        input.clear()
        values[0] = -1f
        assertEquals(1.0, index.search(vector(1f, 0f), 1).single().cosine, 1e-9)
        index.replace(listOf(entry("a", 0f, 1f, "r2")))
        assertEquals("r2", index.search(vector(1f, 0f), 1).single().ref.revision)
        index.clear()
        assertTrue(index.search(vector(1f, 0f), 1).isEmpty())
    }
}
