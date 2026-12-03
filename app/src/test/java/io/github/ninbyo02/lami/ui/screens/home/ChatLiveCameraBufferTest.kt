package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLiveCameraBufferTest {
    @Test
    fun `sampling rejects frames closer than one second or out of order`() {
        val buffer = ChatLiveCameraBuffer()

        assertTrue(buffer.shouldSample(1_000))
        assertTrue(buffer.offer(frame(1_000)))
        assertFalse(buffer.shouldSample(1_999))
        assertFalse(buffer.offer(frame(900)))
        assertFalse(buffer.offer(frame(1_999)))
        assertTrue(buffer.shouldSample(2_000))
        assertTrue(buffer.offer(frame(2_000)))
        assertEquals(listOf(1_000L, 2_000L), timestamps(buffer.snapshot(2_000)))
    }

    @Test
    fun `selection stays chronological and keeps only the latest five frames`() {
        val buffer = ChatLiveCameraBuffer()
        for (timestamp in 0L..5_000L step 1_000L) buffer.offer(frame(timestamp))

        assertEquals(listOf(1_000L, 2_000L, 3_000L, 4_000L, 5_000L), timestamps(buffer.snapshot(5_000)))
        assertEquals(listOf(3_000L, 4_000L, 5_000L), timestamps(buffer.snapshot(5_000, maxFrames = 3)))
        assertEquals(listOf(5_000L), timestamps(buffer.snapshot(5_000, maxFrames = 1)))
        assertTrue(buffer.snapshot(5_000, maxFrames = 0).isEmpty())
    }

    @Test
    fun `expired frames cannot be selected and clearing restarts sampling`() {
        val buffer = ChatLiveCameraBuffer()
        buffer.offer(frame(1_000))
        buffer.offer(frame(2_000))

        assertEquals(listOf(2_000L), timestamps(buffer.snapshot(6_001)))
        assertTrue(buffer.snapshot(7_001).isEmpty())
        assertFalse(buffer.offer(frame(1_000)))

        buffer.clear()
        assertTrue(buffer.offer(frame(1_000)))
        assertEquals(listOf(1_000L), timestamps(buffer.snapshot(1_000)))
    }

    @Test
    fun `snapshot excludes frames added after its requested timestamp`() {
        val buffer = ChatLiveCameraBuffer()
        buffer.offer(frame(1_000))
        buffer.offer(frame(2_000))

        assertEquals(listOf(1_000L), timestamps(buffer.snapshot(1_999)))
        assertEquals(listOf(1_000L, 2_000L), timestamps(buffer.snapshot(2_000)))
    }

    private fun frame(timestampMs: Long) = ChatLiveCameraFrame(byteArrayOf(1), timestampMs)

    private fun timestamps(frames: List<ChatLiveCameraFrame>) = frames.map { it.elapsedRealtimeMs }
}
