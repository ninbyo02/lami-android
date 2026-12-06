package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.SpeechTextBuilder
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamingTtsBreakIndexTest {
    @Test
    fun partialIsoTime_doesNotSpeakInternalColons() {
        val pending = "現在の時刻は2026-11-16T23:29:15+09:"
        assertEquals(emptyList<String>(), splitStreamingTtsText(pending).texts)

        val complete = pending + "00です。"
        val chunks = splitStreamingTtsText(complete)
        assertEquals(listOf(complete), chunks.texts)
        assertEquals(
            "現在の時刻はニセンニジュウロクネンじゅういちがつじゅうろくにち にじゅうさんじにじゅうきゅうふんじゅうごびょう（協定世界時より9時間進んだ時刻）です。",
            SpeechTextBuilder.build(chunks.texts.single()),
        )
    }

    @Test
    fun findStreamingTtsBreakIndex_prefersSentenceBreak() {
        assertEquals(
            8,
            findStreamingTtsBreakIndex("はい、確認します。続けます"),
        )
    }

    @Test
    fun findStreamingTtsBreakIndex_usesJapaneseCommaForEarlySpeech() {
        assertEquals(
            2,
            findStreamingTtsBreakIndex("はい、確認します"),
        )
    }

    @Test
    fun findStreamingTtsBreakIndex_returnsMinusOneWithoutBreak() {
        assertEquals(
            -1,
            findStreamingTtsBreakIndex("確認しています"),
        )
    }

    @Test
    fun burstOfSentencesQueuesFirstSentenceImmediatelyAndKeepsUnfinishedTail() {
        val text = "はい、確認します。次に設定を開きます。少しお待ち"
        val result = splitStreamingTtsText(text)
        assertEquals(listOf("はい、確認します。", "次に設定を開きます。"), result.texts)
        assertEquals("少しお待ち", text.substring(result.consumedLength))
    }

    @Test
    fun cumulativeUpdatesDoNotRepeatSpeechAndFinalFlushPreservesTail() {
        var consumed = 0
        val spoken = mutableListOf<String>()
        val updates = listOf("はい、確認", "はい、確認します。次に", "はい、確認します。次に設定します。お気軽にどうぞ")
        for (update in updates) {
            val chunks = splitStreamingTtsText(update, consumedLength = consumed)
            spoken += chunks.texts
            consumed = chunks.consumedLength
        }
        val finalText = updates.last()
        val tail = splitStreamingTtsText(finalText, final = true, consumedLength = consumed)
        spoken += tail.texts
        consumed = tail.consumedLength
        assertEquals(listOf("はい、", "確認します。", "次に設定します。", "お気軽にどうぞ"), spoken)
        assertEquals(finalText.length, consumed)
        assertEquals(emptyList<String>(), splitStreamingTtsText(finalText, final = true, consumedLength = consumed).texts)
    }

    @Test
    fun finalResponseTrimmedAfterStreamingDoesNotReplaySpokenText() {
        val streamed = "はい、確認します。\n"
        val initial = splitStreamingTtsText(streamed)
        val finalText = streamed.trimEnd()
        val final = splitStreamingTtsText(finalText, final = true, consumedLength = initial.consumedLength)
        assertEquals(emptyList<String>(), final.texts)
        assertEquals(finalText.length, final.consumedLength)
    }

    @Test
    fun trimmedStreamingCompletionDoesNotReplayBeforeFinalEvent() {
        val initial = splitStreamingTtsText("はい、確認します。\n")
        val trimmed = "はい、確認します。"
        val streamingCompletion = splitStreamingTtsText(trimmed, consumedLength = initial.consumedLength)
        val final = splitStreamingTtsText(trimmed, final = true, consumedLength = streamingCompletion.consumedLength)
        assertEquals(emptyList<String>(), streamingCompletion.texts)
        assertEquals(emptyList<String>(), final.texts)
        assertEquals(trimmed.length, final.consumedLength)
    }

    @Test
    fun leadingWhitespaceRemovedAtCompletionDoesNotSkipUnspokenTail() {
        val streamed = "\n はい。続けます"
        val initial = splitStreamingTtsText(streamed)
        assertEquals(listOf("はい。"), initial.texts)
        val final = splitStreamingTtsText(streamed.trim(), final = true, consumedLength = initial.consumedLength)
        assertEquals(listOf("続けます"), final.texts)
        assertEquals(streamed.trim().length, final.consumedLength)
    }

    @Test
    fun leadingWhitespaceNormalizationKeepsCursorStableAcrossIncrementalUpdates() {
        val initial = splitStreamingTtsText("\n はい。次に")
        val next = splitStreamingTtsText("\n はい。次に設定します。", consumedLength = initial.consumedLength)
        assertEquals(listOf("次に設定します。"), next.texts)
        val final = splitStreamingTtsText("はい。次に設定します。", final = true, consumedLength = next.consumedLength)
        assertEquals(emptyList<String>(), final.texts)
    }

    @Test
    fun longSentenceUsesAnEarlierClauseBoundary() {
        val prefix = "まず設定内容を確認します、"
        val text = prefix + "続けて必要な項目を確認します".repeat(12) + "。"
        assertEquals(prefix.length - 1, findStreamingTtsBreakIndex(text))
    }

    @Test
    fun longProseUsesWhitespaceWithoutSplittingWords() {
        val words = List(30) { "streaming" }.joinToString(" ")
        val chunks = splitStreamingTtsText(words, final = true)
        assertEquals(words, chunks.texts.joinToString(""))
        assertEquals(3, chunks.texts.size)
        assertEquals(true, chunks.texts.dropLast(1).all { it.endsWith(" ") && it.length <= 120 })
    }

    @Test
    fun punctuationFreeJapaneseWaitsForALinguisticBoundary() {
        val text = "設定内容を順番に確認しています".repeat(12)
        assertEquals(-1, findStreamingTtsBreakIndex(text))
        assertEquals(listOf(text), splitStreamingTtsText(text, final = true).texts)
    }

    @Test
    fun westernExclamationAndQuestionMarksEndSentences() {
        assertEquals(listOf("Ready!", " Continue?"), splitStreamingTtsText("Ready! Continue?").texts)
    }
}
