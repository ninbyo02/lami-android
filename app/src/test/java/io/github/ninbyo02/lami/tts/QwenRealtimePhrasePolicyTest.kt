package io.github.ninbyo02.lami.tts

import org.junit.Assert.*
import org.junit.Test

class QwenRealtimePhrasePolicyTest {
    @Test fun aCompleteYesOpeningCanStartBeforeTheLongFollowingClause() {
        assertEquals(emptyList<String>(), QwenRealtimePhrasePolicy.splitChatPartial("はい、", opening = true, shortPhrases = true))
        assertEquals(listOf("はい、"), QwenRealtimePhrasePolicy.splitChatPartial("はい、喜んでお手伝い", opening = true, shortPhrases = true))
        assertEquals(emptyList<String>(), QwenRealtimePhrasePolicy.splitChatPartial("はい、喜んでお手伝い", opening = false, shortPhrases = true))
        assertEquals(emptyList<String>(), QwenRealtimePhrasePolicy.splitChatPartial("はいからな町の話", opening = true, shortPhrases = true))
    }
    @Test fun shortStreamingKeepsTheReportedParentheticalItemTogether() {
        for ((open, close) in listOf("（" to "）", "(" to ")", "[" to "]", "［" to "］")) {
            val item = "* **調べ物**${open}情報検索、定義の説明など${close}\n"
            for (deltaSize in listOf(1, 2, 7, item.length)) {
                var pending = ""
                val chunks = mutableListOf<String>()
                for (delta in item.chunked(deltaSize)) {
                    pending += delta
                    val ready = QwenRealtimePhrasePolicy.splitChatPartial(pending, chunks.isEmpty(), shortPhrases = true)
                    chunks += ready
                    pending = pending.substring(ready.sumOf(String::length))
                }
                chunks += QwenRealtimePhrasePolicy.split(pending, shortPhrases = true)
                assertEquals("partition=$deltaSize", listOf(item), chunks)
            }
        }
    }

    @Test fun oversizedAndUnclosedAsidesRemainBoundedAndLossless() {
        for (text in listOf("（" + "説明、".repeat(40) + "）末尾。", "本文（" + "説明、".repeat(40))) {
            var pending = ""
            val chunks = mutableListOf<String>()
            for (character in text) {
                pending += character
                val ready = QwenRealtimePhrasePolicy.split(pending, final = false, shortPhrases = true)
                chunks += ready
                pending = pending.substring(ready.sumOf(String::length))
            }
            chunks += QwenRealtimePhrasePolicy.split(pending, shortPhrases = true)
            assertEquals(text, chunks.joinToString(""))
            assertTrue(chunks.all { it.codePointCount(0, it.length) <= 32 })
        }
    }

    @Test fun shortPhraseBudgetsKeepPronunciationDictionaryWordsTogether() {
        for (word in listOf("歴史", "科学", "喜んで", "映画", "音楽", "要約", "例：", "例:")) for (prefix in listOf(29, 30, 31, 32, 63)) {
            val filler = if (word.startsWith("例")) "・" else "あ"
            val text = filler.repeat(prefix) + word + "についてお話しします。"
            for (deltaSize in listOf(1, 2, 7, text.length)) {
                var pending = ""
                val chunks = mutableListOf<String>()
                for (delta in text.chunked(deltaSize)) {
                    pending += delta
                    val ready = QwenRealtimePhrasePolicy.splitChatPartial(pending, opening = chunks.isEmpty(), shortPhrases = true)
                    chunks += ready
                    pending = pending.substring(ready.sumOf(String::length))
                }
                chunks += QwenRealtimePhrasePolicy.split(pending, shortPhrases = true)
                assertEquals(text, chunks.joinToString(""))
                assertEquals(LamiSupertonicJapaneseText.normalize(text),
                    chunks.joinToString("") { LamiSupertonicJapaneseText.normalize(it) })
                assertTrue(chunks.all { it.codePointCount(0, it.length) <= 32 })
            }
        }
    }

    @Test fun numericTimestampSurvivesAStreamingPhraseBudgetBoundary() {
        val timestamp = "2026-11-16T23:29:15+09:00"
        val text = "現在取得できているスマートフォンの時刻はこちらです " + timestamp + "です。"
        var pending = ""
        val emitted = mutableListOf<String>()
        for (character in text) {
            pending += character
            val ready = QwenRealtimePhrasePolicy.split(pending, final = false)
            emitted += ready
            pending = pending.substring(ready.sumOf(String::length))
        }
        emitted += QwenRealtimePhrasePolicy.split(pending)
        assertEquals(text, emitted.joinToString(""))
        assertTrue(emitted.all { it.codePointCount(0, it.length) <= 32 })
        assertTrue(emitted.any { timestamp in it })
    }

    @Test fun finalGoldenPreviewRemainsOneUtterance() {
        val text = "こんにちは。ラミィがお手伝いします。"
        assertEquals(listOf(text), QwenRealtimePhrasePolicy.split(text))
        assertEquals(listOf("こんにちは。元気ですか。"), QwenRealtimePhrasePolicy.split("こんにちは。元気ですか。"))
    }

    @Test fun shortGreetingWaitsForTheNextCompleteSentence() {
        val first = "こんにちは。"
        val full = first + "ラミィがお手伝いします。"
        assertNull(QwenRealtimePhrasePolicy.nextBoundary(first))
        assertTrue(QwenRealtimePhrasePolicy.split(first + "ラミィが", final = false).isEmpty())
        assertEquals(listOf(full), QwenRealtimePhrasePolicy.split(full, final = false))
    }

    @Test fun chatOpeningStartsAtConfirmedJapanesePunctuationWithoutSplittingNumbers() {
        val opening = "休日の公園散歩は、"
        assertTrue(QwenRealtimePhrasePolicy.splitChatPartial("こんにちは。", opening = true).isEmpty())
        assertEquals(listOf(opening), QwenRealtimePhrasePolicy.splitChatPartial(opening + "気", opening = true))
        for (pending in listOf(opening, opening + "3", "そうですね、たぶん", "現在の値は3.14です")) {
            assertTrue(QwenRealtimePhrasePolicy.splitChatPartial(pending, opening = true).isEmpty())
        }
        assertTrue(QwenRealtimePhrasePolicy.splitChatPartial(opening + "気", opening = false).isEmpty())
    }

    @Test fun shortChatGreetingIsSynthesizedWithItsFollowingQuestion() {
        val full = "こんにちは。何かお手伝いできることはありますか？"
        for (length in 1 until full.length) {
            assertTrue("Premature greeting synthesis at $length characters",
                QwenRealtimePhrasePolicy.splitChatPartial(full.take(length), opening = true).isEmpty())
        }
        assertEquals(listOf(full), QwenRealtimePhrasePolicy.splitChatPartial(full, opening = true))
        assertEquals(listOf(full), QwenRealtimePhrasePolicy.split(full))
        assertEquals(listOf("こんにちは。"), QwenRealtimePhrasePolicy.split("こんにちは。"))
    }

    @Test fun observedNpuFirstSentenceCanStillBeDeliveredImmediately() {
        val text = "休日の公園散歩は、リフレッシュに最適です。"
        assertTrue(text.codePointCount(0, text.length) in 12..32)
        assertEquals(listOf(text), QwenRealtimePhrasePolicy.split(text, final = false))
    }

    @Test fun availableSentencesUseTheRightmostBoundaryWithinTheBudget() {
        val first = "こんにちは。元気ですか。"
        val complete = first + "今日もよろしくお願いします。"
        assertTrue(complete.length <= 32)
        assertEquals(listOf(complete), QwenRealtimePhrasePolicy.split(complete + "次の説明", final = false))
    }

    @Test fun commaFragmentsWaitUntilTheTextBudgetRequiresABreak() {
        val clause = "あ".repeat(11) + "、"
        assertNull(QwenRealtimePhrasePolicy.nextBoundary(clause))
        assertNull(QwenRealtimePhrasePolicy.nextBoundary(clause + "い".repeat(20)))
        assertEquals(clause.length, QwenRealtimePhrasePolicy.nextBoundary(clause + "い".repeat(21)))
        assertEquals(listOf(clause + "短い末尾"), QwenRealtimePhrasePolicy.split(clause + "短い末尾"))
    }

    @Test fun longTextPrefersTheLastAvailableClauseWithoutLosingTail() {
        val first = "\nさらに、動きやすい服装を選び、"
        val second = "タオルやウェットティッシュも用意しておくと便利です。"
        assertEquals(listOf(first, second), QwenRealtimePhrasePolicy.split(first + second))
    }

    @Test fun hardLimitUsesOneCharacterOfLookaheadAndKeepsSurrogatePairs() {
        val first = "あ".repeat(31) + "😀"
        val tail = "続きです。"
        assertNull(QwenRealtimePhrasePolicy.nextBoundary(first))
        assertEquals(listOf(first, tail), QwenRealtimePhrasePolicy.split(first + tail))
        assertEquals(listOf(first), QwenRealtimePhrasePolicy.split(first + "続", final = false))
        assertEquals(32, first.codePointCount(0, first.length))
    }

    @Test fun arbitraryDeltaPartitionsPreserveAllGraphemesAndEveryCharacter() {
        val text = "\nさらに、動きやすい服装を選び、タオルを持参してください。\n" +
            "あ".repeat(31) + "e\u0301" + "あ".repeat(31) + "👨‍👩‍👧‍👦" +
            "あ".repeat(31) + "🇯🇵" + "😀".repeat(40) + "  終わりの短い文です。末尾"
        val safeEnds = LamiQwenTextChunks.characterBoundaries(text).toSet()
        for (size in listOf(1, 2, 3, 7, 33, text.length)) {
            var pending = ""
            val emitted = mutableListOf<String>()
            for (delta in text.chunked(size)) {
                pending += delta
                val ready = QwenRealtimePhrasePolicy.split(pending, final = false)
                emitted += ready
                pending = pending.substring(ready.sumOf(String::length))
            }
            emitted += QwenRealtimePhrasePolicy.split(pending)
            assertEquals(text, emitted.joinToString(""))
            assertTrue(emitted.all { it.codePointCount(0, it.length) <= 32 })
            var end = 0
            for (chunk in emitted) {
                end += chunk.length
                assertTrue("partition=$size unsafe boundary=$end", end in safeEnds)
                assertFalse(chunk.lastOrNull()?.isHighSurrogate() == true)
            }
        }
    }

    @Test fun terminalTailIsOnlyReturnedForFinalInput() {
        assertEquals(emptyList<String>(), QwenRealtimePhrasePolicy.split(""))
        assertEquals(emptyList<String>(), QwenRealtimePhrasePolicy.split("短い末尾", final = false))
        assertEquals(listOf("短い末尾"), QwenRealtimePhrasePolicy.split("短い末尾"))
    }

    @Test fun realtimeVoiceGetsStreamingAndResidentWarmupWithoutChangingLegacyVoices() {
        assertTrue(QWEN_LAMI_REALTIME_VOICE_MODEL_ID.supportsChatReplyStream())
        assertTrue(QWEN_LAMI_REALTIME_VOICE_MODEL_ID.supportsChatModelPrewarm())
        assertTrue(supportsLiveEarlyPlayback(QWEN_LAMI_REALTIME_VOICE_MODEL_ID))
        assertFalse(QWEN_LAMI_VOICE_MODEL_ID.supportsChatModelPrewarm())
        assertFalse(QWEN_LAMI_GPU_VOICE_MODEL_ID.supportsChatModelPrewarm())
        assertFalse(supportsLiveEarlyPlayback(QWEN_LAMI_VOICE_MODEL_ID))
    }
}
