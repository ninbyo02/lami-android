package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.ui.screens.home.splitQwenRealtimeStreamingText
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LamiUniDicPronunciationTest {
    private fun lexicon() = UniDicPronunciationLexicon.read(checkNotNull(javaClass.getResourceAsStream("/lami/tts/unidic/ja-pronunciation.bin.gz")))

    @Test fun usesNewExactPredicateFormsInTheNormalSynthesisPath() {
        assertNull(lexicon().lookup("取仕切る"))
        assertEquals("トリシキル", LamiUniDicPronunciation.unambiguousReading("取仕切る"))
        assertEquals("会議をとりしきる。", LamiSupertonicJapaneseText.nativeInput("会議を取仕切る。"))
        assertEquals("`取仕切る`", LamiSupertonicJapaneseText.nativeInput("`取仕切る`"))
    }

    @Test fun usesExactInflectedFormsAndExcludesAmbiguousReadings() {
        val dictionary = lexicon()
        assertEquals(327_819, dictionary.entryCount)
        assertEquals("フンイキ", dictionary.lookup("雰囲気")?.pronunciation)
        assertEquals("ヨン", dictionary.lookup("読ん")?.pronunciation)
        assertEquals("テーネー", dictionary.lookup("丁寧")?.pronunciation)
        assertEquals("テイネイ", dictionary.lookup("丁寧")?.modelSpelling)
        assertEquals("キョウユウ", dictionary.lookup("共有")?.modelSpelling)
        // Four morae, including the third /u/, with the dictionary's flat accent.
        assertEquals("ユーウツ", dictionary.lookup("憂鬱")?.pronunciation)
        assertEquals("ユウウツ", dictionary.lookup("憂鬱")?.modelSpelling)
        assertEquals("0", dictionary.lookup("憂鬱")?.accentTypes)
        assertNull(dictionary.lookup("生物"))
        assertTrue(dictionary.hasLongerPrefix("雰囲"))
        assertFalse(dictionary.hasLongerPrefix("存在しない接頭辞XYZ"))
    }

    @Test fun preservesTheComparedModelReadingsAndProtectedText() {
        val text = "科学、よーやく、（めえる）、れきし、リョコウサキ、短いものがたり。"
        assertEquals(text, LamiUniDicPronunciation.render(text))
        val result = LamiUniDicPronunciation.render("`整える` https://example.test/整える と整える。")
        assertEquals("`整える` https://example.test/整える とととのえる。", result)
    }

    @Test fun pronunciationUsesConjugatedSurfaceRatherThanLemma() {
        val result = LamiUniDicPronunciation.render("雰囲気を確認しました。読みました。")
        assertEquals("雰囲気を確認しました。よみました。", result)
    }

    @Test fun retainsNominalContextAndConvertsExactInflectedForms() {
        for (label in listOf("憂鬱", "回答", "操作", "設定", "休憩", "（回答）。")) {
            assertEquals(label, LamiUniDicPronunciation.render(label))
        }
        assertEquals("回答を保存します。", LamiUniDicPronunciation.render("回答を保存します。"))
        assertEquals("くわしい説明をお伝えします。", LamiUniDicPronunciation.render("詳しい説明をお伝えします。"))
        assertEquals("あたたかい", LamiUniDicPronunciation.render("暖かい"))
        assertEquals("ととのえる", LamiUniDicPronunciation.render("整える"))
    }

    @Test fun leavesAmbiguousWordsPeopleAndNumericCompoundsIntact() {
        val text = "生物。佐藤さん。1本。20歳。"
        assertEquals(text, LamiUniDicPronunciation.render(text))
    }

    @Test fun expansionStaysWithinTheNativeBudgetAndRetainsEverySourceCharacter() {
        val source = "整えると".repeat(16)
        val result = LamiUniDicPronunciation.analyze(source)
        assertTrue(result.changes.isNotEmpty())
        assertTrue(result.text.codePointCount(0, result.text.length) <= 80)
        var cursor = 0
        val reconstructed = buildString {
            for (change in result.changes) {
                assertEquals(change.surface, source.substring(change.start, change.end))
                append(source, cursor, change.start)
                append(change.reading)
                cursor = change.end
            }
            append(source, cursor, source.length)
        }
        assertEquals(reconstructed, result.text)
    }

    @Test fun nativeNominalEndingPreservesTheComparedLabelsAndCompleteClauses() {
        for (word in listOf("休憩", "丁寧", "翻訳"))
            assertEquals("$word。", LamiSupertonicJapaneseText.nativeInput(word))
        assertEquals("こんにちは。", LamiSupertonicJapaneseText.nativeInput("こんにちは！"))
        for (word in listOf("れきし", "科学", "よーやく", "（めえる）", "はい",
            "確認します。", "（休憩）", "https://example.test", "`休憩`", "佐藤"))
            assertEquals(LamiUniDicPronunciation.render(word), LamiSupertonicJapaneseText.nativeInput(word))
        assertEquals("あたたかい", LamiSupertonicJapaneseText.nativeInput("暖かい"))
        assertEquals("休憩", LamiSupertonicJapaneseText.nativeInput("休憩", useUniDic = false))
        for (word in listOf("雰囲気", "憂鬱", "流暢"))
            assertEquals(word, LamiSupertonicJapaneseText.nativeInput(word))
        assertTrue(LamiSupertonicJapaneseText.prefersCpuDiction("丁寧"))
        assertFalse(LamiSupertonicJapaneseText.prefersCpuDiction("丁寧に説明します。"))
    }

    @Test fun connectedGloomKeepsTheJapaneseReadingWithoutChangingLabelsOrProtectedText() {
        for ((ending, reading) in listOf("お話しします。" to "お話しします。", "説明します。" to "説明します。",
            "教えてください。" to "おしえてください。", "知っていますか？" to "しっていますか？")) {
            val text = "ユウうつについて$ending"
            assertEquals("ゆううつについて$reading", LamiSupertonicJapaneseText.nativeInput(text))
            assertEquals(text, LamiSupertonicJapaneseText.nativeInput(text, useUniDic = false))
        }
        assertEquals("ゆーうつ", LamiSupertonicJapaneseText.nativeInput("ユウうつ"))
        assertEquals("少しゆううつな気分です。", LamiSupertonicJapaneseText.nativeInput("少しユウうつな気分です。"))
        assertEquals("ゆううつを説明します。", LamiSupertonicJapaneseText.nativeInput("ユウうつを説明します。"))
        val protected = "`ユウうつについて` https://example.test/ユウうつについて とユウうつについて。"
        assertEquals("`ユウうつについて` https://example.test/ユウうつについて とゆううつについて。",
            LamiSupertonicJapaneseText.nativeInput(protected))
        val bounded = "あ".repeat(60) + "ユウうつについてお話しします。"
        val actual = LamiSupertonicJapaneseText.nativeInput(bounded)
        assertEquals("あ".repeat(60) + "ゆううつについてお話しします。", actual)
        assertEquals(bounded.codePointCount(0, bounded.length), actual.codePointCount(0, actual.length))
    }

    @Test fun verifiedCorpusKeepsItsInputsAndRoutesWithTheComparedNativeReadings() {
        val resource = checkNotNull(javaClass.getResourceAsStream("/tts/natural-native-reference.json"))
        val rows = com.google.gson.JsonParser.parseReader(resource.reader()).asJsonObject["phrases"].asJsonArray
        for (element in rows) {
            val row = element.asJsonObject
            val source = row["source"].asString
            val expected = when (source) {
                "こんにちは！" -> "こんにちは。"
                "手伝ってほしい作業はありますか？" -> "手伝ってほしい作業はありますか？"
                "（雑談）" -> "雑談。"
                "調べ物（ジョウホウケンサク）" -> "調べ物（じょうほうケンサク）"
                "（アイデア出しなど）" -> "（あいであだしなど）"
                else -> row["native"].asString
            }
            assertEquals(source, expected, LamiSupertonicJapaneseText.nativeInput(source))
            assertFalse(source, LamiSupertonicJapaneseText.prefersCpuDiction(source))
        }
    }

    @Test fun protectsNewDictionaryWordsAcrossStreamingBoundaries() {
        LamiUniDicPronunciation.prepare()
        val text = "あ".repeat(29) + "雰囲気を確かめます。"
        assertTrue(LamiSupertonicJapaneseText.splitsReading(text, 30))
        assertTrue(LamiSupertonicJapaneseText.splitsReading(text, 31))
        assertFalse(LamiSupertonicJapaneseText.splitsReading(text, 32))
        assertTrue(LamiSupertonicJapaneseText.splitsReading("あ".repeat(29) + "雰囲", 31))
    }

    @Test fun dictionaryAwareStreamingRetainsTheWholeGeneralCorpus() {
        LamiUniDicPronunciation.prepare()
        val sources = File("src/androidTest/assets/tts/unidic-cases.tsv").readLines().drop(1)
            .map { it.substringAfterLast('\t') }
        for (body in sources) for (offset in listOf(0, 29, 31, 32)) for (partition in listOf(1, 2, 7)) {
            val source = "あ".repeat(offset) + body
            val pieces = mutableListOf<String>()
            var consumed = 0
            var prefix: String? = null
            fun offer(end: Int, final: Boolean) {
                val update = checkNotNull(splitQwenRealtimeStreamingText(source.take(end), final, consumed, prefix,
                    shortPhrases = true))
                pieces += update.texts
                consumed = update.consumedLength
                prefix = source.take(consumed)
            }
            for (end in 1..source.length step partition) offer(end, false)
            offer(source.length, true)
            assertEquals("offset=$offset partition=$partition: $body", source, pieces.joinToString(""))
            assertEquals(source.length, consumed)
        }
    }
}
