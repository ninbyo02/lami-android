package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class QwenRealtimeSpeechChunksTest {
    @Test fun realtimeVoiceWaitsAtAClauseAndThenReleasesTheCompleteSentence() {
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = 32, realtimeQwenPhrases = true)
        val first = "さらに、動きやすい服装を選び、"
        val tail = "散歩に行きましょう。"
        val spoken = mutableListOf<String>()
        chunks.onPartial(first, spoken::add)
        assertTrue(spoken.isEmpty())
        chunks.onPartial(first + tail, spoken::add)
        assertEquals(listOf(first + tail), spoken)
        chunks.finish(first + tail, spoken::add)
        assertEquals(listOf(first + tail), spoken)
    }

    @Test fun shortGreetingIsHeldAndFinalPreviewIsSpokenWhole() {
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = 32, realtimeQwenPhrases = true)
        val spoken = mutableListOf<String>()
        chunks.onPartial("こんにちは。", spoken::add)
        assertTrue(spoken.isEmpty())
        chunks.finish("こんにちは。ラミィがお手伝いします。", spoken::add)
        assertEquals(listOf("こんにちは。ラミィがお手伝いします。"), spoken)
    }

    @Test fun legacyVoiceStillWaitsForACompleteSentence() {
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = 32)
        val spoken = mutableListOf<String>()
        chunks.onPartial("さらに、動きやすい服装を選び、", spoken::add)
        assertTrue(spoken.isEmpty())
    }

    @Test fun revisedSpokenPrefixCancelsInsteadOfRepeatingOrSkippingNewContent() {
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = 32, realtimeQwenPhrases = true)
        val spoken = mutableListOf<String>()
        var revisions = 0
        val first = "動きやすい服装を選んでから出かけましょう。"
        chunks.onPartial(first, spoken::add)
        chunks.onPartial("まずは、別の服装を選んでください。", spoken::add)
        chunks.finish("まずは、別の服装を選んでください。", { revisions++ }, spoken::add)
        chunks.finish("まずは、別の服装を選んでください。", { revisions++ }, spoken::add)
        assertEquals(listOf(first), spoken)
        assertEquals(1, revisions)
    }

    @Test fun markupStillDefersChunking() {
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = 32, realtimeQwenPhrases = true)
        val spoken = mutableListOf<String>()
        chunks.onPartial("説明として `動きやすい服装を選び、タオルを用意してください。", spoken::add)
        assertTrue(spoken.isEmpty())
    }

    @Test fun boundedEarlyQueueKeepsAllRemainingPlainTextForCompletion() {
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = 32, realtimeQwenPhrases = true)
        val spoken = mutableListOf<String>()
        val full = "動きやすい服装を選んでから、".repeat(80) + "準備はこれで完了です。"
        full.indices.forEach { end -> chunks.onPartial(full.substring(0, end + 1), spoken::add) }
        assertEquals(32, spoken.size)
        chunks.finish(full, spoken::add)
        chunks.finish(full, spoken::add)
        assertEquals(33, spoken.size)
        assertEquals(full, spoken.joinToString(""))
    }
}
