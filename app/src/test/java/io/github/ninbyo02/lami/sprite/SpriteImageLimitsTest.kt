package io.github.ninbyo02.lami.sprite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpriteImageLimitsTest {
    @Test
    fun boundsCheckDimensionsAndPixelCountWithoutOverflow() {
        val limits = SpriteImageLimits.forMemoryClass(256, false)
        assertTrue(limits.accepts(288, 288))
        assertTrue(limits.accepts(576, 576))
        assertTrue(limits.accepts(4096, 1024))
        assertFalse(limits.accepts(4096, 1025))
        assertFalse(limits.accepts(4097, 1))
        assertFalse(limits.accepts(1, 4097))
        assertFalse(limits.accepts(Int.MAX_VALUE, Int.MAX_VALUE))
        assertFalse(limits.accepts(0, 288))
        assertFalse(limits.accepts(288, -1))
    }

    @Test
    fun lowMemoryDevicesUseSmallerImageAndCacheBudgets() {
        for (limits in listOf(SpriteImageLimits.forMemoryClass(256, true), SpriteImageLimits.forMemoryClass(96, false))) {
            assertEquals(1_048_576, limits.maxPixels)
            assertEquals(4L * 1024 * 1024, limits.mouthCacheBytes)
            assertEquals(16L * 1024 * 1024, limits.historyBytes)
            assertTrue(limits.accepts(576, 576))
            assertTrue(limits.accepts(1024, 1024))
            assertFalse(limits.accepts(1024, 1025))
        }
    }
}
