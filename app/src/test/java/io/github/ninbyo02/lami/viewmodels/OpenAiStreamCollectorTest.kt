package io.github.ninbyo02.lami.viewmodels

import java.util.concurrent.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class OpenAiStreamCollectorTest {
    @Test
    fun reasoningSignalsActivityWithoutEnteringTheAnswer() {
        val events = mutableListOf<String>()
        val collector = collector(onActivity = { events += "activity" }, onContent = { events += it })
        val terminal = collector.collect(sse(
            ": keepalive",
            "",
            chunk(thinking = "before answer"),
            chunk(content = "OK"),
            chunk(thinking = "after answer"),
            "data: [DONE]",
        ))
        val result = collector.finish()

        assertTrue(terminal.done)
        assertNull(terminal.finishReason)
        assertEquals(listOf("activity", "activity", "OK", "activity"), events)
        assertEquals("OK", result.text)
        assertEquals("test-model", result.model)
        assertEquals(100L, result.timeToFirstTokenMs)
    }

    @Test
    fun terminalEventIncludesItsContentBeforeTheStreamStops() {
        val updates = mutableListOf<String>()
        val collector = collector(onContent = { updates += it })
        val terminal = collector.collect(sse(
            chunk(content = "answer", thinking = "reasoning", reason = "length"),
            chunk(content = "after finish"),
        ))

        assertEquals("length", terminal.finishReason)
        assertEquals("answer", collector.finish().text)
        assertEquals(listOf("answer"), updates)
    }

    @Test
    fun thinkingOnlyCompletionIsAnEmptyResponse() {
        val updates = mutableListOf<String>()
        val collector = collector(onContent = { updates += it })
        collector.collect(sse(chunk(thinking = "reasoning", reason = "length")))

        val failure = assertThrows(RemoteResponseException::class.java) { collector.finish() }
        assertEquals(RemoteResponseException.Reason.EMPTY_RESPONSE, failure.reason)
        assertTrue(updates.isEmpty())
    }

    @Test
    fun incompleteStreamFailsBeforeFlushingBufferedContent() {
        val updates = mutableListOf<String>()
        val collector = collector(onContent = { updates += it })
        val failure = assertThrows(RemoteResponseException::class.java) {
            collector.collect(sse(chunk(content = "partial"), chunk(content = " buffered")))
        }

        assertEquals(RemoteResponseException.Reason.INCOMPLETE_STREAM, failure.reason)
        assertEquals(listOf("partial"), updates)
    }

    @Test
    fun cancellationDuringThinkingPreventsLaterContent() {
        var cancelled = false
        val updates = mutableListOf<String>()
        val collector = collector(
            ensureActive = { if (cancelled) throw CancellationException("stopped") },
            onActivity = { cancelled = true },
            onContent = { updates += it },
        )
        assertThrows(CancellationException::class.java) {
            collector.collect(sse(chunk(thinking = "reasoning"), chunk(content = "late"), "data: [DONE]"))
        }

        assertTrue(updates.isEmpty())
    }

    @Test
    fun cancellationWhileReadingPreventsDispatchOfTheReceivedEvent() {
        var cancelled = false
        val updates = mutableListOf<String>()
        val collector = collector(
            ensureActive = { if (cancelled) throw CancellationException("stopped") },
            onContent = { updates += it },
        )
        assertThrows(CancellationException::class.java) {
            collector.collect {
                cancelled = true
                chunk(content = "late", reason = "stop")
            }
        }

        assertTrue(updates.isEmpty())
    }

    @Test
    fun finalFlushRetainsSourceWhitespaceAndPublishesBufferedTextOnce() {
        val updates = mutableListOf<String>()
        val collector = collector(onContent = { updates += it })
        collector.collect(sse(chunk(content = "a"), chunk(content = " "), chunk(content = "b"), "data: [DONE]"))
        val result = collector.finish()

        assertEquals("a b", result.text)
        assertEquals(listOf("a", "a b"), updates)
        assertEquals(2, result.assistantUpdateCount)
    }

    @Test
    fun codexSpeechDeltaCanPublishBeforeTheUpdateInterval() {
        val updates = mutableListOf<String>()
        val collector = collector(onContent = { updates += it }, flushOnDelta = { it == "speech" })
        collector.collect(sse(chunk(content = "report "), chunk(content = "speech"), "data: [DONE]"))

        assertEquals(listOf("report ", "report speech"), updates)
        assertEquals(2, collector.finish().assistantUpdateCount)
    }

    private fun collector(
        ensureActive: () -> Unit = {},
        onActivity: () -> Unit = {},
        onContent: (String) -> Unit,
        flushOnDelta: (String) -> Boolean = { false },
    ) = OpenAiStreamCollector(
        elapsedMs = { 100L },
        ensureActive = ensureActive,
        onActivity = onActivity,
        onChunk = {},
        onContent = onContent,
        flushOnDelta = flushOnDelta,
    )

    private fun sse(vararg lines: String): () -> String? {
        val iterator = lines.iterator()
        return { if (iterator.hasNext()) iterator.next() else null }
    }

    private fun chunk(content: String? = null, thinking: String? = null, reason: String? = null): String {
        val delta = JSONObject()
        content?.let { delta.put("content", it) }
        thinking?.let { delta.put("reasoning_content", it) }
        val choice = JSONObject().put("delta", delta)
        reason?.let { choice.put("finish_reason", it) }
        return "data: " + JSONObject().put("model", "test-model").put("choices", JSONArray().put(choice))
    }
}
