package io.github.ninbyo02.lami.asr.foundation.wake

import org.junit.Assert.*
import org.junit.Test

class WakeWordInputBatcherTest {
    @Test
    fun `pinned model decode boundaries preserve the exact input and timing`() {
        val batcher = WakeWordInputBatcher(16)
        val nativeInputs = mutableListOf<Float>()
        val decodedAt = mutableListOf<Int>()
        batcher.use {
            for (frameNumber in 1..88) {
                val frame = FloatArray(320) { sample -> (frameNumber * 320 + sample).toFloat() }
                val input = batcher.append(frame) ?: continue
                nativeInputs.addAll(input.toList())
                val count = if (frameNumber >= 24 && (frameNumber - 24) % 16 == 0) 1 else 0
                batcher.onDecoded(count)
                if (count == 1) decodedAt += frameNumber
            }
            assertEquals(listOf(24, 40, 56, 72, 88), decodedAt)
            assertEquals((1..88).flatMap { number -> (0 until 320).map { (number * 320 + it).toFloat() } }, nativeInputs)
            assertFalse(batcher.hasPendingAudio)
        }
    }

    @Test
    fun `unexpected decoder readiness falls back to immediate complete frames`() {
        val batcher = WakeWordInputBatcher(2)
        val frame = FloatArray(320) { 0.5f }
        batcher.use {
            assertSame(frame, batcher.append(frame))
            batcher.onDecoded(1)
            assertSame(frame, batcher.append(frame))
            batcher.onDecoded(0)
            assertSame(frame, batcher.append(frame))
            batcher.onDecoded(1)
            assertNull(batcher.append(frame))
            assertTrue(batcher.hasPendingAudio)
            assertArrayEquals(frame + frame, batcher.append(frame)!!, 0f)
            batcher.onDecoded(0)
            assertFalse(batcher.hasPendingAudio)
            assertSame(frame, batcher.append(frame))
        }
    }

    @Test
    fun `quiet input is grouped without changing PCM order or losing its decoder position`() {
        WakeWordInputBatcher(2).use { batcher ->
            val first = FloatArray(320)
            batcher.append(first); batcher.onDecoded(1)
            batcher.append(first); batcher.onDecoded(0)
            batcher.append(first); batcher.onDecoded(1)

            val frames = List(8) { index -> FloatArray(320) { index.toFloat() } }
            frames.take(7).forEach { assertNull(batcher.append(it, quiet = true)) }
            val input = batcher.append(frames.last(), quiet = true)!!
            assertArrayEquals(frames.flatMap { it.asList() }.toFloatArray(), input, 0f)
            assertEquals(6 * 320, batcher.bufferedSamplesAfterHit(decodeSteps = 1))
            batcher.onDecoded(4)
            assertFalse(batcher.hasPendingAudio)

            frames.take(3).forEach { assertNull(batcher.append(it, quiet = true)) }
            val flush = batcher.append(frames[3], quiet = false)!!
            assertArrayEquals(frames.take(4).flatMap { it.asList() }.toFloatArray(), flush, 0f)
            batcher.onDecoded(2)
            assertNull(batcher.append(first))
            assertArrayEquals(first + first, batcher.append(first)!!, 0f)
        }
    }

    @Test
    fun `reset discards a partial batch and observes boundaries again`() {
        val batcher = WakeWordInputBatcher(2)
        val frame = FloatArray(320) { -0.25f }
        batcher.use {
            batcher.append(frame); batcher.onDecoded(1)
            batcher.append(frame); batcher.onDecoded(0)
            batcher.append(frame); batcher.onDecoded(1)
            assertNull(batcher.append(frame))
            batcher.reset()
            assertFalse(batcher.hasPendingAudio)
            assertSame(frame, batcher.append(frame))
        }
    }
}
