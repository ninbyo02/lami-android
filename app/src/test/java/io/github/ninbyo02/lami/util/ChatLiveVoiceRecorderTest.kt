package io.github.ninbyo02.lami.util

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLiveVoiceRecorderTest {
    @Test
    fun encodesOnlyCapturedSamplesAsMonoPcm16Wave() {
        val samples = shortArrayOf(Short.MIN_VALUE, -1, 0, Short.MAX_VALUE, 42)
        val bytes = ChatLiveVoiceRecorder.encodeWave(samples, sampleCount = 4)
        val wave = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        assertEquals("RIFF", wave.chunkId())
        assertEquals(bytes.size - 8, wave.int)
        assertEquals("WAVE", wave.chunkId())
        assertEquals("fmt ", wave.chunkId())
        assertEquals(16, wave.int)
        assertEquals(1, wave.short.toInt()) // PCM
        assertEquals(1, wave.short.toInt()) // Mono
        assertEquals(16_000, wave.int)
        assertEquals(32_000, wave.int)
        assertEquals(2, wave.short.toInt())
        assertEquals(16, wave.short.toInt())
        assertEquals("data", wave.chunkId())
        assertEquals(8, wave.int)
        repeat(4) { assertEquals(samples[it], wave.short) }
        assertTrue(!wave.hasRemaining())
    }

    @Test
    fun releasedGestureDoesNotOpenMicrophone() = runBlocking {
        assertNull(ChatLiveVoiceRecorder.recordUntil(CompletableDeferred(true)))
    }

    private fun ByteBuffer.chunkId(): String = ByteArray(4).also { get(it) }.decodeToString()
}
