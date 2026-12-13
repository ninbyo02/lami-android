package io.github.ninbyo02.lami.tts

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

class LamiPostalPronunciationTest {
    companion object {
        @BeforeClass @JvmStatic fun loadPlaces() = LamiPostalPronunciation.prepare()
    }

    @Test fun mappedIndexKeepsTheBundledReadingsAvailableAfterClosingTheFile() {
        val resource = "/lami/tts/names/ja-jmnedict.bin.gz"
        val cacheDirectory = Files.createTempDirectory("lami-reading-test-").toFile()
        try {
            val heap = checkNotNull(javaClass.getResourceAsStream(resource)).use { SpeechReadingIndex.read(it) }
            val mapped = checkNotNull(javaClass.getResourceAsStream(resource)).use { SpeechReadingIndex.read(it, cacheDirectory) }
            assertEquals(heap.size, mapped.size)
            for (row in listOf(0, 15, 16, heap.size / 2, heap.size - 1)) {
                assertEquals(heap.keyUnit(row, 0), mapped.keyUnit(row, 0))
                assertEquals(heap.category(row), mapped.category(row))
                assertEquals(heap.reading(row), mapped.reading(row))
            }
        } finally {
            cacheDirectory.delete()
        }
    }

    @Test fun usesTheMunicipalityOrPrefectureToResolveTownReadings() {
        val examples = mapOf(
            "東京都中央区日本橋" to "とうきょうとちゅうおうくにほんばし",
            "大阪府 大阪市浪速区 日本橋" to "おおさかふおおさかしなにわくにっぽんばし",
            "東京都の日本橋" to "とうきょうとのにほんばし",
            "東京都中央区の日本橋" to "とうきょうとちゅうおうくのにほんばし",
            "大阪の日本橋" to "おおさかのにっぽんばし",
            "静岡市駿河区の丸子" to "しずおかしするがくのまりこ",
            "北海道札幌市中央区大通西1丁目" to "ほっかいどうさっぽろしちゅうおうくおおどおりにし1丁目",
            "京都府八幡市" to "きょうとふやわたし",
            "関ヶ原町" to "せきがはらちょう",
            "奈良県𠮷野郡吉野町" to "ならけんよしのぐんよしのちょう",
            "音威子府村" to "おといねっぷむら",
            "膳所駅へ行きます。" to "ぜぜ駅へ行きます。",
        )
        for ((input, expected) in examples) {
            assertEquals(input, expected, LamiPostalPronunciation.renderIfPrepared(input))
        }
    }

    @Test fun leavesAmbiguousNamesAndOrdinaryWordsUnchanged() {
        for (input in listOf("日本橋", "中央区日本橋", "佐藤", "高田さんに聞きます。", "放出を止めます。",
            "東京都市大学について説明します。", "以下に掲載がない場合", "十三人が参加します。")) {
            assertEquals(input, LamiPostalPronunciation.renderIfPrepared(input))
        }
    }

    @Test fun readsRegisteredSmallAzaWithAndWithoutWrittenMarkers() {
        val cases = mapOf(
            "青森県青森市大字浅虫字内野" to "あおもりけんあおもりしおおあざあさむしあざうちの",
            "青森市浅虫内野" to "あおもりしあさむしうちの",
            "青森県東津軽郡平内町大字小湊字小湊" to "あおもりけんひがしつがるぐんひらないまちおおあざこみなとあざこみなと",
            "いわき市常磐関船町𣖔木作" to "いわきしじょうばんせきふねまちほうのきざく",
        )
        for ((source, reading) in cases) {
            assertEquals(source, "$reading です。", SpeechTextBuilder.build("$source です。", replacePlaceNames = true))
        }
    }

    @Test fun readsStationsAndNaturalFeaturesAndKeepsAmbiguousStationsContextual() {
        val cases = mapOf(
            "放出駅東口に向かいます。" to "はなてん駅東口に向かいます。",
            "喜連瓜破駅で降ります。" to "きれうりわり駅で降ります。",
            "ＪＲ難波駅で降ります。" to "じぇいあーるなんば駅で降ります。",
            "東京都の日本橋駅" to "とうきょうとのにほんばし駅",
            "大阪府の日本橋駅" to "おおさかふのにっぽんばし駅",
            "日本橋駅へ行きます。" to "日本橋駅へ行きます。",
            "安達太良山に登ります。" to "あだたらやまに登ります。",
            "四万十川の河口" to "しまんとがわの河口",
            "喜界島に到着します。" to "きかいじまに到着します。",
            "火山に詳しい人です。" to "火山に詳しい人です。",
        )
        for ((source, reading) in cases) assertEquals(source, reading, LamiPostalPronunciation.renderIfPrepared(source))
        assertEquals("きれうりわりえきで待ち合わせます。", LamiSupertonicJapaneseText.nativeInput("喜連瓜破駅で待ち合わせます。"))
        assertEquals("シマントガワの河口まで歩きます。", LamiSupertonicJapaneseText.nativeInput("四万十川の河口まで歩きます。"))
        assertEquals("これからアダタラ山に登ります。", LamiSupertonicJapaneseText.nativeInput("これから安達太良山に登ります。"))
    }

    @Test fun readsNamesAndNewTermsInTheirOwnContexts() {
        val cases = mapOf(
            "月見里さんに聞きます。" to "やまなしさんに聞きます。",
            "四月一日さんに聞きます。" to "わたぬきさんに聞きます。",
            "四月一日に聞きます。" to "四月一日に聞きます。",
            "井伊直弼を調べます。" to "いいなおすけを調べます。",
            "『銀河鉄道の夜』を読みます。" to "『ぎんがてつどうのよる』を読みます。",
            "木下半太さんに聞きます。" to "きのしたはんたさんに聞きます。",
            "株式会社小岩井乳業です。" to "株式会社こいわいにゅうぎょうです。",
            "「親ガチャ」という用語です。" to "「おやがちゃ」という用語です。",
            "用語：再エネ。" to "用語：さいえね。",
            "高田さんに聞きます。" to "高田さんに聞きます。",
            "`井伊直弼` と https://example.test/放出駅" to "`井伊直弼` と https://example.test/放出駅",
        )
        for ((source, reading) in cases) assertEquals(source, reading, LamiPostalPronunciation.renderIfPrepared(source))
        assertTrue(LamiPostalPronunciation.mayContainPlace("井伊直弼を調べます。"))
        assertEquals("やまなしさんに聞きます。", LamiSupertonicJapaneseText.nativeInput("月見里さんに聞きます。"))
        assertEquals("やまなしさんが会議をとりしきる。", LamiSupertonicJapaneseText.nativeInput("月見里さんが会議を取仕切る。"))
    }

    @Test fun holdsIncompleteNamesWithTheContextThatDisambiguatesThem() {
        val fragments = listOf(listOf("月見里", "さ", "んに聞きます。"),
            listOf("「", "親ガチャ", "」です。"), listOf("用語：", "再エ", "ネ。"))
        for (parts in fragments) {
            val joined = parts.joinToString("")
            val stream = JapaneseSpeechStream(protectMorphology = false)
            assertEquals(listOf(joined), parts.flatMapIndexed { index, text -> stream.append(text, final = index == parts.lastIndex) })
            for (offset in 25..32) {
                val input = "あ".repeat(offset) + joined
                val chunks = QwenRealtimePhrasePolicy.split(input, shortPhrases = true)
                val name = joined.substringBefore("に聞き").substringBefore("です。").removeSuffix("。")
                assertTrue(input, chunks.any { name in it })
            }
        }
    }

    @Test fun appliesTheReadingsInBothSpeechFrontends() {
        val text = "東京都中央区日本橋です。大阪市浪速区日本橋です。"
        val spoken = "とうきょうとちゅうおうくにほんばしです。おおさかしなにわくにっぽんばしです。"
        assertEquals(spoken, SpeechTextBuilder.build(text, replacePlaceNames = true))
        assertEquals(spoken.replaceFirst("とうきょうと", "トウキョウト"), LamiSupertonicJapaneseText.split(text).joinToString("") {
            LamiSupertonicJapaneseText.nativeInput(it)
        })
        val adachi = LamiSupertonicJapaneseText.split("東京都足立区西新井").single()
        assertEquals("トウキョウトあだちくにしあらい", LamiSupertonicJapaneseText.nativeInput(adachi))
        assertEquals("ぜぜ駅に向かいます。", LamiSupertonicJapaneseText.nativeInput("膳所駅に向かいます。"))
        assertEquals("しずおかしするがくのまりこへ向かいます。",
            LamiSupertonicJapaneseText.nativeInput("静岡市駿河区の丸子へ向かいます。"))
        assertEquals("東京都中央区日本橋、とうきょうとちゅうおうくにほんばし", SpeechTextBuilder.build(
            "`東京都中央区日本橋`、東京都中央区日本橋", replacePlaceNames = true,
        ))
    }

    @Test fun keepsTheAddressTogetherAcrossTransportAndSynthesisLimits() {
        val name = "東京都中央区日本橋"
        val expected = "トウキョウトちゅうおうくにほんばし"
        for (placeOffset in 25..32) {
            val input = "あ".repeat(placeOffset) + name + "です。"
            val chunks = QwenRealtimePhrasePolicy.split(input, shortPhrases = true)
            assertEquals(input, chunks.joinToString(""))
            assertTrue(chunks.any { name in it })
        }
        val stream = JapaneseSpeechStream()
        val parts = stream.append("行き先は東京都中央区日") + stream.append("本橋です。", final = true)
        assertTrue(parts.any { name in it })

        val longInput = "あ".repeat(76) + name + "です。"
        val nativeParts = LamiSupertonicJapaneseText.split(longInput).map { LamiSupertonicJapaneseText.nativeInput(it) }
        assertEquals("あ".repeat(76) + expected + "です。", nativeParts.joinToString(""))
        assertTrue(nativeParts.all { it.codePointCount(0, it.length) <= VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS })
    }

    @Test fun usesJisKanaAndPreservesOtherUnicodeAndLiteralText() {
        val text = "ｶﾞ か゜ ㇷ゜ 𠀋 𠮷野 𠮟る 髙﨑"
        assertEquals("ガ か゚ ㇷ゚ 𠀋 𠮷野 𠮟る 髙﨑", prepareSpeechUnicode(text))
        assertEquals("ガ か゚ ㇷ゚ 𠀋 吉野 叱る 高崎", JisX0213SpeechText.normalize(text, forSynthesis = true))
        assertEquals("吉野", JisX0213SpeechText.normalize("𠮷\uDB40\uDD00野", forSynthesis = true))
        assertEquals(listOf("あ".repeat(79), "か゚。"), VoiceAuditionTextChunks.split("あ".repeat(79) + "か゚。"))
        assertFalse(32 in LamiQwenTextChunks.characterBoundaries("あ".repeat(31) + "か゜。"))
        val literal = "`髙﨑市` https://example.test/大阪市浪速区日本橋"
        assertEquals(literal, JisX0213SpeechText.normalize(literal, forSynthesis = true))
        assertEquals(literal, LamiPostalPronunciation.renderIfPrepared(literal))
    }
}
