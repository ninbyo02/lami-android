package io.github.ninbyo02.lami.ui.screens.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveConversationSpeechChunksTest {
    @Test
    fun startsFirstSentenceWhileLocalGenerationIsStillRunningAndQueuesFinalTailOnce() = runTest {
        val chunks = LiveConversationSpeechChunks()
        val firstSpeech = CompletableDeferred<String>()
        val finishGeneration = CompletableDeferred<Unit>()
        val spoken = mutableListOf<String>()
        val speak: (String) -> Unit = {
            spoken.add(it)
            firstSpeech.complete(it)
        }

        val generation = async {
            chunks.onPartial("  カメラには、赤い本が", speak)
            assertFalse(chunks.hasQueuedSpeech)
            chunks.onPartial("  カメラには、赤い本があります。次の文もあります。\n最後の", speak)
            finishGeneration.await()
            val finalText = "カメラには、赤い本があります。次の文もあります。\n最後の説明です"
            chunks.finish(finalText, speak)
            chunks.finish(finalText, speak)
        }

        assertEquals("カメラには、赤い本があります。", firstSpeech.await())
        assertFalse(generation.isCompleted)
        assertEquals(listOf("カメラには、赤い本があります。"), spoken)
        finishGeneration.complete(Unit)
        generation.await()
        assertEquals(listOf("カメラには、赤い本があります。", "次の文もあります。最後の説明です"), spoken)
    }

    @Test
    fun usesFinalOnlySpeechForMarkupAndUnconfirmedPunctuation() {
        for (text in listOf(
            "部屋には、赤い本が",
            "First reply. More text?",
            "URL は https://example.com/path。詳しくはこちら。",
            "こちらは [リンク。](https://example.com) です。",
            "「赤い本があります。」と書いてあります。",
            "<think>一時的な内容です。</think>回答です。",
            "1. 一覧の項目です。",
            "```\nコード内の句点です。",
        )) {
            val chunks = LiveConversationSpeechChunks()
            val spoken = mutableListOf<String>()
            chunks.onPartial(text, spoken::add)
            assertFalse(text, chunks.hasQueuedSpeech)
            assertTrue(text, spoken.isEmpty())
            chunks.finish(text, spoken::add)
            assertEquals(listOf(sanitizeAssistantTextForTts(text)), spoken)
        }
    }

    @Test
    fun matchesEquivalentNormalizedPrefixAndStopsForChangedPrefix() {
        val sameSpeech = LiveConversationSpeechChunks()
        val spoken = mutableListOf<String>()
        sameSpeech.onPartial("部屋に ✨赤い本があります。", spoken::add)
        sameSpeech.finish("部屋に 赤い本があります。次です。", spoken::add)
        assertEquals(listOf("部屋に 赤い本があります。", "次です。"), spoken)

        val changedSpeech = LiveConversationSpeechChunks()
        var revised = false
        changedSpeech.onPartial("赤い本があります。", spoken::add)
        changedSpeech.finish("青い本があります。次です。", { revised = true }, spoken::add)
        assertTrue(revised)
        assertEquals(listOf("部屋に 赤い本があります。", "次です。", "赤い本があります。"), spoken)
    }

    @Test
    fun terminalReplyWithNoTailDoesNotRepeatFirstSentence() {
        val chunks = LiveConversationSpeechChunks()
        val spoken = mutableListOf<String>()
        chunks.onPartial("\n  赤い本があります。", spoken::add)
        chunks.finish("赤い本があります。", spoken::add)
        chunks.onPartial("赤い本があります。次です。", spoken::add)
        assertEquals(listOf("赤い本があります。"), spoken)
    }

    @Test
    fun optionalSecondSentenceIsQueuedInOrderAndOnlyOnce() {
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = 2)
        val spoken = mutableListOf<String>()
        val first = "赤い本があります。"
        val second = "青い箱もあります。"
        val tail = "窓に近いです。最後の説明です"
        chunks.onPartial("  ${first}青い箱も", spoken::add)
        chunks.onPartial(first, spoken::add)
        assertEquals(listOf(first), spoken)
        chunks.onPartial(first + second + tail, spoken::add)
        chunks.onPartial(first + second + tail, spoken::add)
        assertEquals(listOf(first, second), spoken)
        chunks.finish(first + second + tail, spoken::add)
        chunks.finish(first + second + tail, spoken::add)
        assertEquals(listOf(first, second, tail), spoken)
    }

    @Test
    fun continuouslyQueuesConfirmedSentencesAndReadsTheFinalTailOnce() {
        val chunks = LiveConversationSpeechChunks(streamConfirmedSentences = true)
        val spoken = mutableListOf<String>()
        val sentences = listOf("雨が降っています。", "傘を持って出ましょう。", "足元にも気をつけてください。")
        val prefix = sentences.joinToString("")
        val tail = "帰りも降りそうです"
        chunks.onPartial(prefix + "帰りも", spoken::add)
        chunks.onPartial(prefix + "帰りも降り", spoken::add)
        assertEquals(sentences, spoken)
        chunks.finish(prefix + tail, spoken::add)
        chunks.finish(prefix + tail, spoken::add)
        assertEquals(sentences + tail, spoken)
    }

    @Test
    fun continuationUsesAConfirmedCommaWhenPlaybackIsRunningLow() {
        val chunks = LiveConversationSpeechChunks(allowOpeningClause = true, streamConfirmedSentences = true)
        val spoken = mutableListOf<String>()
        val first = "雨の日にも気持ちよく過ごせます。"
        val clause = "帰りに雨が降りそうなら、"
        val rest = "折りたたみ傘を持っていきましょう。"
        val progress = chunks.sentenceProgress
        chunks.onPartial(first, spoken::add)
        progress.recordFirstAudioTime(codePoints = 20, elapsedMs = 400)
        progress.queue(FloatArray(24_000) { 0.1f })
        progress.isPausedAt(2_400)
        chunks.onPartial(first + clause + "折りたたみ", spoken::add)
        assertEquals(listOf(first), spoken)
        progress.isPausedAt(12_000)
        chunks.onPartial(first + clause, spoken::add)
        assertEquals(listOf(first), spoken)
        chunks.onPartial(first + clause + "折りたたみ傘", spoken::add)
        assertEquals(listOf(first, clause), spoken)
        chunks.finish(first + clause + rest, spoken::add)
        assertEquals(listOf(first, clause, rest), spoken)
    }

    @Test
    fun rollingSpeechLeavesAQuotedContinuationForFinalSanitization() {
        val chunks = LiveConversationSpeechChunks(allowOpeningClause = true, streamConfirmedSentences = true)
        val spoken = mutableListOf<String>()
        val first = "ご説明します。"
        chunks.onPartial(first, spoken::add)
        chunks.sentenceProgress.apply {
            recordFirstAudioTime(codePoints = 20, elapsedMs = 400)
            queue(FloatArray(24_000) { 0.1f })
            isPausedAt(12_000)
        }
        val quoted = "「帰りに雨が降りそうなら、傘を持っていきましょう。」と伝えました。"
        chunks.onPartial(first + quoted, spoken::add)
        assertEquals(listOf(first), spoken)
        chunks.finish(first + quoted, spoken::add)
        assertEquals(listOf(first, sanitizeAssistantTextForTts(quoted)), spoken)
    }

    @Test
    fun optionalSecondSentenceDoesNotSkipMarkup() {
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = 2)
        val spoken = mutableListOf<String>()
        val first = "赤い本があります。"
        val tail = "こちらは[リンク。](https://example.com)です。次の説明です。"
        chunks.onPartial(first + tail, spoken::add)
        assertEquals(listOf(first), spoken)
        chunks.finish(first + tail, spoken::add)
        assertEquals(listOf(first, sanitizeAssistantTextForTts(tail)), spoken)
    }

    @Test
    fun optionalSecondSentenceWaitsForFinalWhenQueuedPrefixWasRevised() {
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = 2)
        val spoken = mutableListOf<String>()
        var revised = false
        val first = "赤い本があります。"
        val changed = "青い本があります。次の文です。"
        chunks.onPartial(first, spoken::add)
        chunks.onPartial(changed, spoken::add)
        assertEquals(listOf(first), spoken)
        chunks.finish(changed, { revised = true }, spoken::add)
        assertTrue(revised)
        assertEquals(listOf(first), spoken)
    }

    @Test
    fun optionalOpeningClauseStartsOnLookaheadAndQueuesTheRemainingTextOnce() {
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = 2, allowOpeningClause = true)
        val spoken = mutableListOf<String>()
        val opening = "画面の左側には、"
        val restOfFirst = "赤い丸があり、中央に近いです。"
        val tail = "右側には青い四角があります。背景は白です。"

        chunks.onPartial("  " + opening, spoken::add)
        assertFalse(chunks.hasQueuedSpeech)

        chunks.onPartial("  ${opening}赤", spoken::add)
        assertTrue(chunks.hasQueuedSpeech)
        assertEquals(listOf(opening), spoken)

        chunks.onPartial(opening + "赤い丸があり、中央", spoken::add)
        assertEquals(listOf(opening), spoken)

        val full = opening + restOfFirst + tail
        chunks.onPartial(full, spoken::add)
        chunks.onPartial(full, spoken::add)
        assertEquals(listOf(opening, restOfFirst), spoken)

        chunks.finish(full, spoken::add)
        chunks.finish(full, spoken::add)
        assertEquals(listOf(opening, restOfFirst, tail), spoken)
        assertEquals(sanitizeAssistantTextForTts(full), spoken.joinToString(""))
    }

    @Test
    fun openingClauseIsOptInAndKeepsAnAlreadyCompleteSentenceTogether() {
        val opening = "画面の左側には、"
        val firstSentence = opening + "赤い丸があります。"
        val tail = "右側には青い四角があります。"

        for (allowOpeningClause in listOf(false, true)) {
            val chunks = LiveConversationSpeechChunks(maxEarlySentences = 2, allowOpeningClause = allowOpeningClause)
            val spoken = mutableListOf<String>()
            val partial = if (allowOpeningClause) opening else opening + "赤"
            chunks.onPartial(partial, spoken::add)
            assertTrue(spoken.isEmpty())

            chunks.onPartial(firstSentence + tail, spoken::add)
            chunks.finish(firstSentence + tail, spoken::add)
            assertEquals(listOf(firstSentence, tail), spoken)
        }
    }

    @Test
    fun optionalOpeningClauseWaitsForUnsafeOrOutOfRangeCandidates() {
        val unsafe = listOf(
            "「画面の左側には、赤",
            "```\n画面の左側には、赤",
            "画面には[リンク]があり、赤",
            "画面にはhttps://example.com/があり、赤",
            "画面の左側に2.5個あり、赤",
            "画面の左側には,赤",
            "画面の左側には，赤",
            "画面の左側には、123",
            "窓の左側に、赤",
            "赤".repeat(16) + "、青",
        )
        for (partial in unsafe) {
            val chunks = LiveConversationSpeechChunks(maxEarlySentences = 2, allowOpeningClause = true)
            val spoken = mutableListOf<String>()
            chunks.onPartial(partial, spoken::add)
            assertFalse(partial, chunks.hasQueuedSpeech)
            assertTrue(partial, spoken.isEmpty())
        }
    }

    @Test
    fun optionalOpeningClauseCancelsWhenTheFinalReplyRevisesTheSpokenPrefix() {
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = 2, allowOpeningClause = true)
        val spoken = mutableListOf<String>()
        val opening = "画面の左側には、"
        val revised = "画面の右側には、青い四角があります。"
        var cancellationCount = 0
        chunks.onPartial(opening + "赤", spoken::add)
        chunks.onPartial(revised, spoken::add)
        chunks.finish(revised, { cancellationCount++ }, spoken::add)
        chunks.finish(revised, { cancellationCount++ }, spoken::add)
        assertEquals(1, cancellationCount)
        assertEquals(listOf(opening), spoken)
    }
    @Test
    fun optInSentenceLimitKeepsCapacityForTheFinalRemainderWithoutReplacement() {
        val limit = io.github.ninbyo02.lami.tts.QWEN_STREAMING_EARLY_SENTENCE_LIMIT
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = limit)
        val queue = kotlinx.coroutines.channels.Channel<String>(capacity = limit + 1)
        val spoken = mutableListOf<String>()
        val speak: (String) -> Unit = { text ->
            assertTrue("No replacement fallback should be needed", queue.trySend(text).isSuccess)
            spoken += text
        }
        val sentence = "画面の右には青い四角があります。"
        val full = sentence.repeat(limit + 2) + "最後の説明です"
        for (end in 1..full.length step 7) chunks.onPartial(full.substring(0, end), speak)
        chunks.onPartial(full, speak)
        assertEquals(limit, spoken.size)
        chunks.finish(full, speak)
        chunks.finish(full, speak)
        assertEquals(limit + 1, spoken.size)
        assertEquals(full, spoken.joinToString(""))
        queue.close()
    }

    @Test
    fun optInStopsWhenAnAlreadySpokenPrefixIsRevised() {
        val chunks = LiveConversationSpeechChunks(maxEarlySentences = 32)
        val spoken = mutableListOf<String>()
        var revised = false
        chunks.onPartial("赤い丸があります。青い四角もあります。", spoken::add)
        chunks.finish("緑の丸があります。青い四角もあります。", { revised = true }, spoken::add)
        assertTrue(revised)
        assertEquals(listOf("赤い丸があります。", "青い四角もあります。"), spoken)
    }

}
