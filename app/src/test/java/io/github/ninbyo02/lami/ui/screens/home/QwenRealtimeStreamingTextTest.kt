package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class QwenRealtimeStreamingTextTest {
    @Test fun trimmedTrailingLineBreaksDoNotCancelOrRepeatQueuedSpeech() {
        val queued = "最後までお手伝いします。\n\n"
        val completed = queued.trimEnd()
        for (final in listOf(false, true)) {
            val result = requireNotNull(splitQwenRealtimeStreamingText(completed, final, queued.length, queued, shortPhrases = true))
            assertEquals(emptyList<String>(), result.texts)
            assertEquals(completed.length, result.consumedLength)
            assertTrue(requireNotNull(splitQwenRealtimeStreamingText(completed, true,
                result.consumedLength, completed, shortPhrases = true)).texts.isEmpty())
        }
        assertNull(splitQwenRealtimeStreamingText("最後までご案内します。", true, queued.length, queued, shortPhrases = true))
    }

    @Test fun reportedGreetingReplyUsesOneSynthesisForAllStreamingPartitions() {
        val full = "こんにちは。何かお手伝いできることはありますか？"
        for (partitionSize in listOf(1, 2, 3, 7, full.length)) {
            var consumed = 0
            var prefix: String? = null
            var partial = ""
            val spoken = mutableListOf<String>()
            for (delta in full.chunked(partitionSize)) {
                partial += delta
                val ready = requireNotNull(splitQwenRealtimeStreamingText(partial, false, consumed, prefix))
                spoken += ready.texts
                consumed = ready.consumedLength
                prefix = partial.take(consumed)
            }
            spoken += requireNotNull(splitQwenRealtimeStreamingText(full, true, consumed, prefix)).texts
            assertEquals("partition=$partitionSize", listOf(full), spoken)
        }
    }

    @Test fun firstClauseQueuesBeforeTheSentenceAndFollowingClausesUseTheRegularPolicy() {
        val first = "休日の公園散歩は、"
        val next = "日差しが気になったら、帽子をかぶりましょう。"
        val partial = requireNotNull(splitQwenRealtimeStreamingText(first + "日", false, 0, null))
        assertEquals(listOf(first), partial.texts)
        assertTrue(requireNotNull(splitQwenRealtimeStreamingText(
            first + "日差しが気になったら、帽", false, partial.consumedLength, first,
        )).texts.isEmpty())
        val final = requireNotNull(splitQwenRealtimeStreamingText(first + next, true, partial.consumedLength, first))
        assertEquals(listOf(next), final.texts)
    }

    @Test fun cumulativeUpdatesSpeakEachRawCharacterOnceAndPreserveTheTail() {
        val text = "\nさらに、動きやすい服装を選び、タオルを用意してください。最後の説明"
        var consumed = 0
        var prefix: String? = null
        val spoken = mutableListOf<String>()
        for (end in text.indices) {
            val current = text.substring(0, end + 1)
            val chunks = requireNotNull(splitQwenRealtimeStreamingText(current, false, consumed, prefix))
            consumed = chunks.consumedLength
            prefix = current.trimStart().substring(0, consumed)
            spoken += chunks.texts
        }
        val tail = requireNotNull(splitQwenRealtimeStreamingText(text, true, consumed, prefix))
        spoken += tail.texts
        assertEquals(text.trimStart(), spoken.joinToString(""))
        assertEquals(text.trimStart().length, tail.consumedLength)
        assertTrue(requireNotNull(splitQwenRealtimeStreamingText(
            text, true, tail.consumedLength, text.trimStart(),
        )).texts.isEmpty())
    }

    @Test fun aRevisionOfSpokenPrefixIsRejectedBeforeAnyReplacementText() {
        val first = "動きやすい服装を選んでから出かけましょう。"
        assertNull(splitQwenRealtimeStreamingText(
            "まずは、全く別の服装を選んでください。", true, first.length, first,
        ))
        assertNull(splitQwenRealtimeStreamingText(first, false, first.length - 1, first))
    }

    @Test fun completedOutputTrimmingKeepsTheSamePrefixOrigin() {
        val first = "動きやすい服装を選んでから出かけましょう。"
        val a = requireNotNull(splitQwenRealtimeStreamingText("\n " + first, false, 0, null))
        assertEquals(listOf(first), a.texts)
        val b = requireNotNull(splitQwenRealtimeStreamingText(first + "タオルも持参してください。", true, a.consumedLength, first))
        assertEquals(listOf("タオルも持参してください。"), b.texts)
    }
}
