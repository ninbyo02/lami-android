package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.LamiSupertonicJapaneseText
import io.github.ninbyo02.lami.tts.SpeechTextBuilder
import io.github.ninbyo02.lami.tts.readMarkdownLinkLabelsForSpeech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingSpeechCompletenessTest {
    @Test fun summarySurvivesBothTheReportedAsideAndAStandaloneListItem() {
        verifyPartitions("手伝ってほしい作業はありますか？（例：文章の作成、要約、翻訳、アイデア出しなど）\n最後のご案内",
            "（例：文章の作成、要約、翻訳、アイデア出しなど）")
        verifyPartitions("* **翻訳**\n* **要約**\n* **ブレインストーミングのお相手**\n最後まで読みます。")
    }

    @Test fun greetingAndHobbyListKeepTheirReadingsAcrossPartialUpdates() {
        verifyPartitions("はい、喜んでお話し相手になりますよ😊\n\n今日はどんなことについて話したいですか？\n\n" +
            "* 興味のある趣味（読書、映画、音楽、ゲームなど）\n最後までお話しします。",
            "興味のある趣味（読書、映画、音楽、ゲームなど）")
    }

    @Test fun proseWithParenthesesAndBracketsKeepsEveryClauseAndTheFinalTail() {
        verifyPartitions("今日は歴史(れきし)と科学[かがく]の話です。水はH2Oです;身近な例も説明します。最後のご案内")
    }

    @Test fun listReplyKeepsAllItemsAcrossTokenAndPhraseBoundaries() {
        verifyPartitions("こんにちは！😊 今日はいかがお過ごしですか？\n\n" +
            "何かお手伝いできることはありますか？例えば…\n\n" +
            "* **調べ物**（情報検索、定義の説明など）\n" +
            "* **文章作成**（メール、ブログ記事、アイデア出しなど）\n" +
            "* **翻訳**\n* **雑談相手**\n* **学習のお手伝い**（語学練習、知識の確認など）\n\n" +
            "どうぞ、お気軽にご要望を教えてくださいね！✨", "調べ物（情報検索、定義の説明など）")
    }

    @Test fun linksAndAnnotationKeepTheSuffixWhenTheirSyntaxArrivesInSeparateUpdates() {
        verifyPartitions("前の文です。[気象庁](https://example.test/forecast_(Tokyo))の情報です。[注]も確認してください。末尾の説明")
    }

    @Test fun knowledgeMailAndPlanningAreNeverSplitAtAShortPhraseBoundary() {
        for (word in listOf("知識", "メール", "企画", "企画など")) {
            for (offset in 28..32) verifyPartitions("あ".repeat(offset) + word + "の話をします。最後まで読みます。", word)
        }
    }

    @Test fun travelDestinationsAndShortStoriesStayTogetherAcrossStreamingBoundaries() {
        for (word in listOf("旅行先", "短い物語")) {
            for (offset in 28..32) {
                verifyPartitions("あ".repeat(offset) + word + "の話をします。最後まで読みます。", word + "の")
                verifyPartitions("あ".repeat(offset) + word + "を紹介します。最後まで読みます。", word + "を")
            }
        }
    }

    private fun verifyPartitions(full: String, together: String? = null) {
        val expected = canonical(sanitizeAssistantTextForTts(full))
        for (size in listOf(1, 2, 3, 7, 31, 32, full.length)) {
            var consumed = 0
            var prefix: String? = null
            val spoken = mutableListOf<String>()
            fun update(raw: String, final: Boolean) {
                val text = assistantStreamingSpeechText(raw, final)
                val ready = requireNotNull(splitQwenRealtimeStreamingText(text, final, consumed, prefix, shortPhrases = true))
                spoken += ready.texts.map(::sanitizeAssistantStreamingProseForTts)
                consumed = ready.consumedLength
                prefix = text.trimStart().take(consumed)
            }
            var partial = ""
            for (delta in full.chunked(size)) { partial += delta; update(partial, false) }
            update(full, true)
            assertEquals("partition=$size; spoken=$spoken", expected, spoken.joinToString("") { canonical(it) })
            if (together != null) assertTrue("partition=$size; spoken=$spoken", spoken.any { together in it })
            val before = spoken.size
            update(full, true)
            assertEquals("A repeated final event must not repeat speech", before, spoken.size)
        }
    }

    private fun canonical(text: String): String = if (text.isBlank()) "" else
        LamiSupertonicJapaneseText.normalize(SpeechTextBuilder.build(text)).filter(Char::isLetterOrDigit)
}
