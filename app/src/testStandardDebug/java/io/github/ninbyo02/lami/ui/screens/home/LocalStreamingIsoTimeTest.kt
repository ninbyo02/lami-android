package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalStreamingIsoTimeTest {
    @Test
    fun `keeps ISO dates and timestamps readable when streamed one character at a time`() {
        for (value in listOf("2026-11-17", "2026-11-16T23:23:17+09:00", "2026-11-16T14:23:17Z")) {
            assertEquals(value, render(value.map(Char::toString)))
        }
    }

    @Test
    fun `preserves only provided spaces without changing decoded subwords`() {
        val chunks = listOf("The", " ", "date", " ", "is", " ", "2026", " - ", "11", "-", "16")

        assertEquals("The date is 2026 - 11-16", render(chunks))
        assertEquals("1 2", render(listOf("1", " ", "2")))
        assertEquals("Page 2 Today", render(listOf("Page 2", " ", "Today")))
        assertEquals("RECOVERED", render(listOf("RE", "COVER", "ED")))
    }

    private fun render(chunks: List<String>): String {
        val context = StreamingAppendContext()
        val builder = StringBuilder()
        chunks.forEach { appendMarkdownStreamingChunk(builder, it, context) }
        return builder.toString()
    }
}
