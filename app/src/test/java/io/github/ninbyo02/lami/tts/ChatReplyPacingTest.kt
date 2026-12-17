package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantStreamingTextForTts
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import io.github.ninbyo02.lami.ui.screens.home.splitQwenRealtimeStreamingText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class ChatReplyPacingTest {
    @Test fun sentenceRestsKeepEverySpeechSampleAndAreCountedInLayoutSpacing() {
        val parts = listOf(FloatArray(24 * 300) { 0.2f }, FloatArray(24 * 160))
        val original = ChatReplyPcm.prepare(parts, trailingPauseMillis = 160).blocks().flatMap { it.asSequence() }.toList().toFloatArray()
        for (sentence in listOf("確認します。", "こんにちは！", "何かありますか？", "「確認します。」")) {
            val prepared = ChatReplyPacing.prepare(sentence, parts)
            val audio = prepared.blocks().flatMap { it.asSequence() }.toList().toFloatArray()
            assertArrayEquals(original, audio.copyOfRange(0, original.size), 0f)
            assertEquals(350 * 24, prepared.trailingQuietFrames())
            for ((breaks, gap) in listOf(1 to 400, 2 to 650)) {
                assertEquals(gap * 24, prepared.trailingQuietFrames() +
                    ChatReplyPacing.additionalSilenceFrames(breaks, prepared.trailingQuietFrames(), true))
            }
        }
    }

    @Test fun unfinishedClausesAndWordLabelsKeepTheirShortExistingTail() {
        val parts = listOf(FloatArray(24 * 300) { 0.2f }, FloatArray(24 * 160))
        val original = ChatReplyPcm.prepare(parts, trailingPauseMillis = 160).blocks().flatMap { it.asSequence() }.toList().toFloatArray()
        for (text in listOf("説明して", "じょうほうけんさく", "調べ物（ジョウホウケンサク）")) {
            val actual = ChatReplyPacing.prepare(text, parts).blocks().flatMap { it.asSequence() }.toList().toFloatArray()
            assertArrayEquals(original, actual, 0f)
        }
    }

    @Test fun exampleLabelIsSeparateWhileItsCompleteAsideStaysBalanced() {
        assertEquals(listOf("たとえば。", "ぶんしょうのさくせい", "、", "よーやく", "、", "（翻訳など）"),
            LamiSupertonicJapaneseText.split("（例：文章の作成、要約、翻訳など）"))
        assertEquals(listOf("質問はありますか？", "たとえば。", "れきし", "、", "（科学など）"),
            LamiSupertonicJapaneseText.split("質問はありますか？（例：歴史、科学など）"))
        assertEquals(190 * 24, ChatReplyPacing.additionalSilenceFrames(0, 160 * 24, hasSpeech = true, afterExample = true))
        assertEquals(240 * 24, ChatReplyPacing.additionalSilenceFrames(1, 160 * 24, hasSpeech = true, afterExample = true))
    }

    @Test fun commaPartsKeepTheWordsAndCompleteNestedParentheses() {
        val source = "調べ物（情報検索、定義の説明など）を確認し、次に進みます。"
        val pieces = LamiSupertonicJapaneseText.split(source)
        assertEquals(listOf("調べ物（ジョウホウケンサク）", "、", "（定義の説明など）を確認し", "、", "次に進みます。"), pieces)
        assertEquals(LamiSupertonicJapaneseText.normalize(source).filter(Char::isLetterOrDigit), pieces.joinToString("").filter(Char::isLetterOrDigit))
        assertEquals(listOf("「赤（丸）」", "、", "「青（四角）」"), ChatReplyPacing.splitCommaPauses("「赤（丸）、青（四角）」"))
    }

    @Test fun commasRespectExistingBreaksWithoutDelayingTheFirstWord() {
        assertEquals(0, ChatReplyPacing.additionalSilenceFrames(0, 0, false, false, true))
        assertEquals(90 * 24, ChatReplyPacing.additionalSilenceFrames(0, 160 * 24, true, false, true))
        assertEquals(190 * 24, ChatReplyPacing.additionalSilenceFrames(0, 160 * 24, true, true, true))
        assertEquals(490 * 24, ChatReplyPacing.additionalSilenceFrames(2, 160 * 24, true, false, true))
        val amount = "金額は1,000円です。"
        assertEquals(listOf(amount), ChatReplyPacing.splitCommaPauses(amount))
        assertEquals(listOf("金額はせんえんです。"), LamiSupertonicJapaneseText.split(amount))
    }

    @Test fun aTinyCpuOpeningLeavesTimeToPrepareTheFollowingClause() {
        assertEquals(910L, ChatReplyPacing.cpuOpeningReserveMillis(490 * 24))
        assertEquals(650L, ChatReplyPacing.cpuOpeningReserveMillis(1_200 * 24))
        assertEquals(0L, ChatReplyPacing.cpuOpeningReserveMillis(2_500 * 24))
    }

    @Test fun lineAndParagraphBoundariesSurviveEveryStreamingPartition() {
        val source = "\n\nこんにちは。\n\n* 調べ物（情報検索、定義の説明など）\n* 要約\n\n最後のご案内。\n"
        for (size in listOf(1, 2, 7, 31, source.length)) {
            var consumed = 0
            var prefix: String? = null
            val tokens = mutableListOf<String>()
            fun update(text: String, final: Boolean) {
                val ready = requireNotNull(splitQwenRealtimeStreamingText(text, final, consumed, prefix, shortPhrases = true))
                consumed = ready.consumedLength
                prefix = text.trimStart().take(consumed)
                for (raw in ready.texts) {
                    val clean = sanitizeAssistantStreamingTextForTts(raw, preserveLayout = true)
                    if (clean.isEmpty()) continue
                    val spoken = if (clean.isBlank()) "" else SpeechTextBuilder.build(clean)
                    tokens += LamiSupertonicJapaneseText.split(ChatReplyPacing.retainLayout(clean, spoken))
                }
            }
            var partial = ""
            for (delta in source.chunked(size)) { partial += delta; update(partial, false) }
            update(source, true)
            var pending = 0
            var spoken = false
            val breaks = mutableListOf<Int>()
            for (token in tokens) {
                if (ChatReplyPacing.isComma(token)) continue
                if (token.isBlank()) pending = (pending + ChatReplyPacing.breakCount(token)).coerceAtMost(2)
                else {
                    if (spoken && pending > 0) breaks += pending
                    pending = 0; spoken = true
                }
            }
            assertEquals("partition=$size; tokens=$tokens", listOf(2, 1, 2), breaks)
            fun canonical(text: String) = text.replace("よーやく", "ヨーヤク").filter(Char::isLetterOrDigit)
            val expected = canonical(LamiSupertonicJapaneseText.normalize(SpeechTextBuilder.build(
                sanitizeAssistantTextForTts(source, preserveLayout = true))))
            assertEquals(expected, canonical(tokens.joinToString("")))
        }
    }

    @Test fun whitespaceUpdatesCarryOneParagraphWithoutBecomingSpeech() {
        assertEquals("\n\n", ChatReplyPacing.retainLayout("\r\n\r\n", ""))
        assertEquals("\n文。\n\n", ChatReplyPacing.retainLayout("\n文。\n\n", "文。"))
        assertEquals("最初。\n\n要約\n映画", sanitizeAssistantTextForTts("最初。\n\n要約\n映画", preserveLayout = true))
    }

    @Test fun structuralBreaksNeverDelayTheFirstWordAndAccountForTheExistingTail() {
        assertEquals(0, ChatReplyPacing.additionalSilenceFrames(2, 0, hasSpeech = false))
        assertEquals(240 * 24, ChatReplyPacing.additionalSilenceFrames(1, 160 * 24, hasSpeech = true))
        assertEquals(490 * 24, ChatReplyPacing.additionalSilenceFrames(2, 160 * 24, hasSpeech = true))
        assertEquals(0, ChatReplyPacing.additionalSilenceFrames(0, 160 * 24, hasSpeech = true))
    }
}
