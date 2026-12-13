package io.github.ninbyo02.lami.ui.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveInferenceProgressTest {
    @Test
    fun `elapsed time stops when the response completes`() {
        val progress = LiveInferenceProgress(startedAtMs = 1000)
        assertFalse(progress.isComplete)
        assertEquals(500L, progress.elapsedMs(1500))
        progress.complete(1800)
        progress.complete(2100)
        assertTrue(progress.isComplete)
        assertEquals(800L, progress.elapsedMs(3000))
    }

    @Test
    fun `display rate uses Unicode code points after the first visible sample`() {
        val rate = InferenceDisplayRate()
        assertNull(rate.sample(null, 1000))
        assertNull(rate.sample(" \n", 1100))
        assertNull(rate.sample("日", 1400))
        assertEquals(4.0, requireNotNull(rate.sample("日本😀", 1900)), 0.001)
        assertEquals(2.0, requireNotNull(rate.sample("日本😀", 2400)), 0.001)
        assertNull(rate.sample("日", 2500))
    }
}
