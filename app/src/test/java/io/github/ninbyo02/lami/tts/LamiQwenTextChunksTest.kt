package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test

class LamiQwenTextChunksTest {
    @Test
    fun `blank lines keep short speech paragraphs independent`() {
        val attribution = "しゅってんは、気象庁です。"
        val summary = "予報を要約しました。"

        assertEquals(listOf(attribution, summary), LamiQwenTextChunks.paragraphs("$attribution\n\n$summary"))
        assertEquals(listOf(attribution), LamiQwenTextChunks.paragraphs(attribution))
    }

    @Test
    fun `complete remainder takes precedence and needs one prefill estimate`() = runBlocking {
        val text = "甲。乙、丙丁"
        val measured = mutableListOf<String>()

        val result = LamiQwenTextChunks.split(text, 128) {
            measured += it
            8
        }

        assertEquals(listOf(text), result)
        assertEquals(listOf(text), measured)
    }

    @Test
    fun `realtime chunks preserve the complete text within the codec frame budget`() = runBlocking {
        val text = "あ".repeat(20) + "、" + "い".repeat(10) + "。最後まで読み上げます。"
        val chunks = LamiQwenTextChunks.split(text, 256, maxAudioFrames = 128) { 24 }

        assertEquals(text, chunks.joinToString(""))
        assertEquals("あ".repeat(20) + "、", chunks.first())
        assertFalse(chunks.any { LamiQwenTextChunks.audioReserve(it) > 128 })
    }

    @Test
    fun `rejected longer prefixes do not rule out earlier sentence boundaries`() = runBlocking {
        val text = "甲。乙。丙、丁戊"
        val fitting = setOf("甲。", "甲。乙。丙、", "甲。乙。丙、丁", "乙。丙、丁戊")
        val measured = mutableListOf<String>()

        val result = LamiQwenTextChunks.split(text, 128) {
            measured += it
            if (it in fitting) 8 else 1_000
        }

        assertEquals(listOf("甲。", "乙。丙、丁戊"), result)
        assertEquals(listOf(text, "甲。乙。", "甲。", "乙。丙、丁戊"), measured)
    }

    @Test
    fun `furthest fitting grapheme stays whole at the code point limit`() = runBlocking {
        val opening = "👩🏽‍💻".repeat(8)
        val tail = "e\u0301終"
        val measured = mutableListOf<String>()

        val result = LamiQwenTextChunks.split(opening + tail, 256) {
            measured += it
            8
        }

        assertEquals(listOf(opening, tail), result)
        assertEquals(result, measured)
    }

    @Test
    fun `cancellation during the estimate stops the selection`() = runBlocking {
        val measured = mutableListOf<String>()
        var completed = false
        val result = async {
            val context = currentCoroutineContext()
            LamiQwenTextChunks.split("甲。乙、丙丁", 128) {
                measured += it
                context.cancel()
                8
            }
            completed = true
        }

        try {
            result.await()
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(1, measured.size)
            assertFalse(completed)
        }
    }
}
