package io.github.ninbyo02.lami.memory.core

import kotlin.test.*

class MemoryCoreTest {
    @Test fun cosineAndRecordSemanticsArePlatformNeutral() {
        val space = MemoryEmbeddingSpace("fixture", "1", "1", 2)
        val vector = MemoryEmbedding(space, floatArrayOf(1f, 2f))
        assertEquals(1.0, vector.cosine(vector), 1e-9)
        val record = GeneralMemoryRecord("id", "local", 1, "title", "content", 1, 2, 10)
        assertTrue(record.usable(2))
        assertFalse(record.usable(10))
        assertFalse(record.copy(lifecycle = GeneralMemoryLifecycle.ARCHIVED).usable(3))
        assertEquals("PERSONAL", record.sensitivity)
    }
}
