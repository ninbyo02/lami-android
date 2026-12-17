package io.github.ninbyo02.lami.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LamiSupertonicJapaneseTextTest {
    @Test fun sentenceEndsFollowTheTextBeforePunctuationIsAdjustedForSynthesis() {
        val text = "まず、科学。\n次は2.5ですか？ 例：朝に確認します。"
        val sentenceEnds = mutableListOf<Int>()
        val phrases = LamiSupertonicJapaneseText.split(text) { sentenceEnds.add(it) }

        assertEquals(LamiSupertonicJapaneseText.split(text), phrases)
        assertEquals(listOf("まず", "、", "科学", "\n", "次は2.5ですか？", "たとえば。", "朝に確認します。"), phrases)
        assertEquals(listOf(2, 4, 6), sentenceEnds)
    }

    @Test fun numericMeterQuantitiesKeepAllDigitsAndTheSavedUnitReadingInConnectedSpeech() {
        for ((source, expected) in listOf("16" to "じゅうろく", "25" to "にじゅうご", "33" to "さんじゅうさん", "2000" to "にせん", "２５" to "にじゅうご")) {
            val phrase = "半径およそ${source}メートルです。"
            val prepared = LamiSupertonicJapaneseText.normalize(phrase)
            assertEquals("半径およそ${expected}メートルです。", prepared)
            assertEquals(prepared, LamiSupertonicJapaneseText.normalize(prepared))
            val manual = SpeechQualityRule("meter", "test", "メートル", "メートル。",
                SpeechQualityProfile("めーとる", 7), "user", 1, nativeAliases = listOf("メートル", "メートル。"))
            val native = LamiSupertonicJapaneseText.nativeInput(prepared)
            assertEquals("半径およそ${expected}めーとるです。",
                SpeechQualitySnapshot("test", listOf(manual)).decision(prepared, native)?.nativeText)
        }
        assertEquals("`25メートル` https://example.test/25メートル A25メートル",
            LamiSupertonicJapaneseText.normalize("`25メートル` https://example.test/25メートル A25メートル"))
        assertEquals("ぜろてんごメートル、にせんメートル", LamiSupertonicJapaneseText.normalize("0.5メートル、2,000メートル"))
        for ((amount, expected) in listOf(0L to "ぜろ", 300L to "さんびゃく", 600L to "ろっぴゃく", 800L to "はっぴゃく",
            3000L to "さんぜん", 8000L to "はっせん", 10_000L to "いちまん", 100_000_000L to "いちおく"))
            assertEquals(expected, SpeechJapaneseDateTime.cardinal(amount))
    }

    @Test fun kilometerAndYenQuantitiesKeepEveryPlaceAndTheUnit() {
        val source = "手前側が約70 km、奥側が約１００ｋｍです。合計1,980円です。"
        val expected = "手前側が約ななじゅうキロメートル、奥側が約ひゃっキロメートルです。合計せんきゅうひゃくハチじゅうえんです。"
        assertEquals(expected, LamiSupertonicJapaneseText.normalize(source))
        assertEquals(expected, LamiSupertonicJapaneseText.normalize(expected))
        val literals = "`70 km` https://example.test/100km A70km、70 km/h、`1,980円`"
        assertEquals(literals, LamiSupertonicJapaneseText.normalize(literals))
        assertEquals("ひゃくてんごキロメートルとひゃくメートル",
            LamiSupertonicJapaneseText.normalize("100.5 kmと100メートル"))
    }

    @Test fun streamedDistanceAndThousandsSeparatorKeepTheQuantityTogether() {
        val yen = JapaneseSpeechStream()
        val yenParts = yen.append("合計1,") + yen.append("980円です。", final = true)
        assertEquals("合計1,980円です。", yenParts.joinToString(""))
        assertTrue(yenParts.any { "1,980円" in it })
        val distance = JapaneseSpeechStream()
        val distanceParts = distance.append("約70 ") + distance.append("k") + distance.append("mです。", final = true)
        assertEquals("約70 kmです。", distanceParts.joinToString(""))
        assertTrue(distanceParts.any { "70 km" in it })
        val reply = "この区間の運賃は通常より高いものの、" + "1,980円ほどです。"
        assertTrue(QwenRealtimePhrasePolicy.split(reply, shortPhrases = true).any { "1,980円" in it })
    }

    @Test fun generalJapaneseWordsRemainWholeAtTheSynthesisLimit() {
        val prefix = "この話を".repeat(19) + "それで"
        assertEquals(79, prefix.length)
        for (word in listOf("説明", "観察", "確認", "柔らかい", "できれば", "整えれば")) {
            val source = prefix + word + "という言葉です。"
            val pieces = LamiSupertonicJapaneseText.split(source)
            assertEquals(source, pieces.joinToString(""))
            assertTrue("$word: $pieces", pieces.any { word in it })
        }
    }

    @Test fun politeConditionalAndDepictionKeepTheComparedCompleteReadings() {
        assertEquals("もしよろしければ、風景をびょうしゃします。",
            LamiSupertonicJapaneseText.normalize("もしよろしければ、風景を描写します。"))
        assertEquals("よろしければ、びょうしゃの説明をします。",
            LamiSupertonicJapaneseText.normalize("宜しければ、描写の説明をします。"))
        for (source in listOf("描写", "描写。", "（描写）", "(描写)"))
            assertEquals(source, listOf("びょうしゃ"), LamiSupertonicJapaneseText.split(source))
        for (source in listOf("よろしければ", "よろしければ。", "（よろしければ）", "(宜しければ)"))
            assertEquals(source, listOf("よろしければ"), LamiSupertonicJapaneseText.split(source))
        val protected = "`よろしければ 描写 宜しければ` https://example.test/描写 と描写。"
        assertEquals("`よろしければ 描写 宜しければ` https://example.test/描写 とびょうしゃ。",
            LamiSupertonicJapaneseText.normalize(protected))
        val once = LamiSupertonicJapaneseText.normalize("もし宜しければ、人物を描写します。")
        assertEquals(once, LamiSupertonicJapaneseText.normalize(once))
    }

    @Test fun shortPlaceLabelsUseTheComparedCpuPcmWithoutChangingSentenceRouting() {
        for (text in listOf("あだちく", "あだちく。", "（あだちく）", "(あだちく)"))
            assertTrue(text, LamiSupertonicJapaneseText.prefersCpuDiction(text))
        for (text in listOf("あだちくの予定を確認します。", "足立区", "きかく"))
            assertFalse(text, LamiSupertonicJapaneseText.prefersCpuDiction(text))
    }

    @Test fun conditionalBaAndDepictionStayInsideTheSameStreamingWord() {
        for (word in listOf("よろしければ", "宜しければ", "描写")) {
            val prefix = "あ".repeat(31)
            val source = prefix + word + "、続きです。"
            for (offset in 1 until word.length)
                assertTrue(word, LamiSupertonicJapaneseText.splitsReading(source, prefix.length + offset))
            assertTrue(word, LamiSupertonicJapaneseText.splitsReading(prefix + word.dropLast(1), prefix.length + word.length - 1))
        }
    }

    @Test fun reportedPlaceDayAndZeroMinutesUseTheRequestedReadings() {
        assertEquals("あだちく、じゅうしちにち、ぜろふん",
            LamiSupertonicJapaneseText.normalize("足立区、17日、00分"))
        for ((source, reading) in listOf("足立区" to "あだちく", "17日" to "じゅうしちにち", "00分" to "ぜろふん")) {
            val pieces = LamiSupertonicJapaneseText.split(SpeechTextBuilder.build(source))
            assertEquals(listOf(reading), pieces.map(LamiSupertonicJapaneseText::nativeInput))
        }
        assertEquals("あだちくの予定はじゅうしちにちのじゅうじぜろふんです。",
            LamiSupertonicJapaneseText.normalize("足立区の予定は17日の10時00分です。"))
    }

    @Test fun calendarAndClockFormatsShareTheSameSeventeenthAndZeroMinuteReadings() {
        for (source in listOf("17日", "１７日", "1７日", "１7日"))
            assertEquals("じゅうしちにち", LamiSupertonicJapaneseText.normalize(source))
        for (source in listOf("0分", "00分", "０分", "００分", "0０分", "０0分"))
            assertEquals("ぜろふん", LamiSupertonicJapaneseText.normalize(source))
        assertEquals("ニセンニジュウロクネンじゅういちがつじゅうしちにち じゅうじぜろふん",
            LamiSupertonicJapaneseText.normalize("2026-11-17 10:00"))
        val iso = SpeechTextBuilder.build("2026-11-17T10:00:00+09:00")
        assertTrue(LamiSupertonicJapaneseText.normalize(iso).startsWith("ニセンニジュウロクネンじゅういちがつじゅうしちにち じゅうじぜろふん"))
    }

    @Test fun requestedCountersDoNotChangeOtherNumbersDecimalsCodeOrUrls() {
        val unchanged = "117日、217日、100分、000分、0.00分、1,00分、A17日、A00分、0分の1"
        assertEquals(unchanged, LamiSupertonicJapaneseText.normalize(unchanged))
        val protected = "`足立区 17日 00分` https://example.test/足立区/17日/00分"
        assertEquals(protected, LamiSupertonicJapaneseText.normalize(protected))
        val prepared = LamiSupertonicJapaneseText.normalize("足立区の予定は17日10時00分です。")
        assertEquals(prepared, LamiSupertonicJapaneseText.normalize(prepared))
    }

    @Test fun reportedWordsAndCounterPrefixesStayTogetherDuringStreaming() {
        for (budget in listOf(16, 24, 32, 80)) {
            val prefix = "あ".repeat(budget - 1)
            for (word in listOf("足立区", "17日", "１７日", "00分", "００分")) {
                val text = prefix + word + "の予定です。"
                for (offset in 1 until word.length)
                    assertTrue("$word at $budget+$offset", LamiSupertonicJapaneseText.splitsReading(text, prefix.length + offset))
                assertTrue(LamiSupertonicJapaneseText.splitsReading(prefix + word.dropLast(1), prefix.length + word.length - 1))
            }
        }
    }

    @Test fun gloomKeepsFourMoraeInLabelsAndConnectedSpeechWithoutInsertedPauses() {
        for (word in listOf("憂鬱", "憂うつ", "ゆううつ", "ユウウツ", "ユーウツ")) {
            for (source in listOf(word, "$word。", "（$word）", "($word)"))
                assertEquals(source, listOf("ユウうつ"), LamiSupertonicJapaneseText.split(source))
            assertEquals("ユウうつについてお話しします。", LamiSupertonicJapaneseText.normalize("${word}についてお話しします。"))
        }
        assertEquals("少しユウうつな気分です。", LamiSupertonicJapaneseText.normalize("少し憂鬱な気分です。"))
        assertEquals("`憂鬱` https://example.test/憂鬱 とユウうつ。",
            LamiSupertonicJapaneseText.normalize("`憂鬱` https://example.test/憂鬱 と憂鬱。"))
        val prefix = "あ".repeat(29)
        assertTrue(LamiSupertonicJapaneseText.splitsReading(prefix + "憂鬱について", 30))
        assertTrue(LamiSupertonicJapaneseText.splitsReading(prefix + "憂", 30))
    }

    @Test fun companionKeepsItsCompleteSuffixAcrossLabelsAndConnectedSpeech() {
        for (label in listOf("雑談相手", "雑談相手。", "（雑談相手）", "(雑談相手)"))
            assertEquals(listOf("ざつだんあいて"), LamiSupertonicJapaneseText.split(label))
        assertEquals("ざつだんあいてになれます。", LamiSupertonicJapaneseText.normalize("雑談相手になれます。"))
    }

    @Test fun keepsTheSummaryReadingInListsAndSentences() {
        assertEquals("ヨーヤク", LamiSupertonicJapaneseText.normalize("要約"))
        assertEquals("文章をヨーヤクします。", LamiSupertonicJapaneseText.normalize("文章を要約します。"))
        assertEquals("（れい、ぶんしょうのさくせい、ヨーヤク、翻訳、アイデア出しなど）",
            LamiSupertonicJapaneseText.normalize("（例：文章の作成、要約、翻訳、アイデア出しなど）"))
        assertEquals("れい、えいがやおんがく。", LamiSupertonicJapaneseText.normalize("例:映画や音楽。"))
        assertEquals("れい、よじはっぷん", LamiSupertonicJapaneseText.normalize("例:04:08"))
        assertEquals("事例：条例：比例：", LamiSupertonicJapaneseText.normalize("事例：条例：比例："))
        assertEquals("`要約` https://example.test/要約 とヨーヤク。",
            LamiSupertonicJapaneseText.normalize("`要約` https://example.test/要約 と要約。"))
        assertEquals("`例：` https://example.test/例： と れい、ヨーヤク。",
            LamiSupertonicJapaneseText.normalize("`例：` https://example.test/例： と 例：要約。"))
    }

    @Test fun providesConversationalReadingsInTheReportedGreetingAndHobbyList() {
        assertEquals("はい、よろこんでお話し相手になりますよ。",
            LamiSupertonicJapaneseText.normalize("はい、喜んでお話し相手になりますよ。"))
        assertEquals("興味のある趣味（読書、えいが、おんがく、ゲームなど）",
            LamiSupertonicJapaneseText.normalize("興味のある趣味（読書、映画、音楽、ゲームなど）"))
        assertEquals("よろこんで、えいがやおんがくのお話をします。",
            LamiSupertonicJapaneseText.normalize("喜んで、映画や音楽のお話をします。"))
        assertEquals("えいが館とおんがく会。よろこんでお引き受けします。",
            LamiSupertonicJapaneseText.normalize("映画館と音楽会。喜んでお引き受けします。"))
    }

    @Test fun providesExplicitReadingsInOrdinarySentences() {
        val display = "歴史と科学についてお話しします。"
        assertEquals("れきしと科学についてお話しします。", LamiSupertonicJapaneseText.normalize(display))
        assertEquals("歴史と科学についてお話しします。", display)
        assertEquals(listOf("れきしについて。", "科学について。"),
            LamiSupertonicJapaneseText.split("歴史について。科学について。"))
        assertEquals("調べ物（ジョウホウケンサク）", LamiSupertonicJapaneseText.normalize("調べ物（情報検索）"))
    }

    @Test fun keepsRelatedWordsAndExistingKanaReadings() {
        assertEquals("歴代の化学者とれきし的な科学の本。れきしとかがく。",
            LamiSupertonicJapaneseText.normalize("歴代の化学者と歴史的な科学の本。れきしとかがく。"))
    }

    @Test fun leavesCodeAndUrlContentsIntact() {
        val display = "`歴史と科学、喜んで映画と音楽`、https://example.test/科学/歴史/映画/音楽/喜んで と 歴史と科学。"
        assertEquals("`歴史と科学、喜んで映画と音楽`、https://example.test/科学/歴史/映画/音楽/喜んで と れきしと科学。",
            LamiSupertonicJapaneseText.normalize(display))
    }

    @Test fun preservesDateTimeAndQuantityReadingsAlongsideTheDictionary() {
        assertEquals("ニセンニジュウロクネンじゅういちがつにじゅうさんにち、よじはっぷん、五ボルトで科学とれきしを学ぶ。",
            LamiSupertonicJapaneseText.normalize("2026-11-23、04:08、5Vで科学と歴史を学ぶ。"))
    }

    @Test fun normalizingAnAlreadyPreparedPhraseIsIdempotent() {
        val prepared = LamiSupertonicJapaneseText.normalize("科学と歴史を学びます。例：喜んで映画や音楽の話もします。")
        assertEquals(prepared, LamiSupertonicJapaneseText.normalize(prepared))
    }

    @Test fun listProsodyKeepsTheSentenceAndCompoundReadings() {
        assertEquals("（れい、れきし、科学）", LamiSupertonicJapaneseText.normalize("（例：歴史、科学）"))
        for (label in listOf("歴史", "歴史。", "（歴史）", "(歴史)", "れきし", "（レキシ）")) {
            assertEquals(label, listOf("れきし"), LamiSupertonicJapaneseText.split(label))
        }
        assertEquals("れきし。れきしについて。日本のれきし。れきし的な話。",
            LamiSupertonicJapaneseText.normalize("歴史。歴史について。日本の歴史。歴史的な話。"))
        assertEquals(listOf("ぶんしょうのさくせい"), LamiSupertonicJapaneseText.split("（文章の作成）"))
        assertEquals(listOf("ぶんしょうのさくせい"), LamiSupertonicJapaneseText.split("文章の作成"))
        assertEquals("文章の作成をお手伝いします。", LamiSupertonicJapaneseText.normalize("文章の作成をお手伝いします。"))
        assertEquals("`文章の作成、歴史` https://example.test/文章の作成、れきし。",
            LamiSupertonicJapaneseText.normalize("`文章の作成、歴史` https://example.test/文章の作成、歴史。"))
    }

    @Test fun writingLabelsAreNotCutWhileTheNextCharacterIsPending() {
        val text = "あ".repeat(28) + "文章の作成をお手伝いします。"
        for (boundary in 29..32) assertTrue(LamiSupertonicJapaneseText.splitsReading(text, boundary))
        assertTrue(LamiSupertonicJapaneseText.splitsReading("あ".repeat(28) + "文章の作", 32))
        assertTrue(LamiSupertonicJapaneseText.splitsReading(text, 33))
        assertFalse(LamiSupertonicJapaneseText.splitsReading(text, 34))
        val prepared = LamiSupertonicJapaneseText.normalize("（例：文章の作成、歴史、科学）")
        assertEquals(prepared, LamiSupertonicJapaneseText.normalize(prepared))
    }

    @Test fun knowledgeMailAndPlanningKeepTheirComparedPronunciations() {
        assertEquals(listOf("ちしき", "、", "（めえる）", "、", "（きかく）"),
            LamiSupertonicJapaneseText.split("知識、メール、企画"))
        assertEquals(listOf("ちしき"), LamiSupertonicJapaneseText.split("（知識）"))
        assertEquals(listOf("（めえる）"), LamiSupertonicJapaneseText.split("メール。"))
        assertEquals(listOf("（きかく）"), LamiSupertonicJapaneseText.split("（企画）"))
        assertEquals(listOf("（企画など）"), LamiSupertonicJapaneseText.split("（企画など）"))
        assertEquals("ちしきの確認や、メールの作成、きかくの相談など。",
            LamiSupertonicJapaneseText.normalize("知識の確認や、メールの作成、企画の相談など。"))
        val prepared = LamiSupertonicJapaneseText.normalize("（例：知識、メール、企画など）")
        assertEquals(prepared, LamiSupertonicJapaneseText.normalize(prepared))
    }

    @Test fun theThreeRevisedLabelsKeepTheSameReadingAcrossListPunctuation() {
        for ((word, reading) in listOf("科学" to "科学", "要約" to "よーやく", "メール" to "（めえる）")) {
            for (source in listOf(word, "$word。", "（$word）", "($word)")) {
                assertEquals(source, listOf(reading), LamiSupertonicJapaneseText.split(source))
            }
        }
        assertEquals(listOf("科学", "、", "よーやく", "、", "（めえる）"),
            LamiSupertonicJapaneseText.split("科学、要約、メール。"))
        assertEquals("科学的な説明。文章をヨーヤクします。メールの作成です。",
            LamiSupertonicJapaneseText.normalize("科学的な説明。文章を要約します。メールの作成です。"))
        assertEquals(listOf("文章作成（めえる）", "、", "（ブログ記事など）"),
            LamiSupertonicJapaneseText.split("文章作成（メール、ブログ記事など）"))
        assertEquals("メールの作成と、文章作成（めえる、ブログ記事など）です。",
            LamiSupertonicJapaneseText.normalize("メールの作成と、文章作成（メール、ブログ記事など）です。"))
    }

    @Test fun newReadingsLeaveCodeAndAddressesIntact() {
        assertEquals("`知識 メール 企画` https://example.test/知識/メール/企画 mailto:user@example.test ちしき・メール・きかく",
            LamiSupertonicJapaneseText.normalize("`知識 メール 企画` https://example.test/知識/メール/企画 mailto:user@example.test 知識・メール・企画"))
    }

    @Test fun travelAndStoryLabelsUseTheComparedReadingsWhileConnectedPhrasesStayWhole() {
        assertEquals(listOf("（リョコウサキ）", "、", "（短いものがたり）"),
            LamiSupertonicJapaneseText.split("旅行先、短い物語。"))
        assertEquals(listOf("（リョコウサキ）"), LamiSupertonicJapaneseText.split("（旅行先）"))
        assertEquals(listOf("（短いものがたり）"), LamiSupertonicJapaneseText.split("（短い物語）"))
        val connected = "旅行先のご相談、短い物語の作成をお手伝いします。旅行先を調べ、短い物語を紹介します。"
        assertEquals("旅行先のご相談、短いものがたりの作成をお手伝いします。旅行先を調べ、短いものがたりを紹介します。",
            LamiSupertonicJapaneseText.normalize(connected))
        val prepared = LamiSupertonicJapaneseText.normalize("（例：旅行先、短い物語）")
        assertEquals(prepared, LamiSupertonicJapaneseText.normalize(prepared))
    }

    @Test fun travelAndStoryReadingsDoNotRewriteCodeOrUrls() {
        assertEquals("`旅行先 短い物語` https://example.test/旅行先/短い物語 リョコウサキ・短いものがたり",
            LamiSupertonicJapaneseText.normalize("`旅行先 短い物語` https://example.test/旅行先/短い物語 旅行先・短い物語"))
    }

    @Test fun searchAsideUsesItsComparedReadingWithoutChangingOtherContexts() {
        for (source in listOf("調べ物（情報検索、定義の説明など）", "調べ物 (情報検索、定義の説明など)")) {
            val prepared = LamiSupertonicJapaneseText.normalize(source)
            assertTrue(prepared.contains("ジョウホウケンサク"))
            assertEquals(prepared, LamiSupertonicJapaneseText.normalize(prepared))
            assertTrue(LamiSupertonicJapaneseText.split(source).any { "ジョウホウケンサク" in it })
        }
        assertEquals("じょうほうけんさくをお手伝いします。", LamiSupertonicJapaneseText.normalize("情報検索をお手伝いします。"))
        assertEquals("`調べ物（情報検索）` https://example.test/情報検索 じょうほうけんさく",
            LamiSupertonicJapaneseText.normalize("`調べ物（情報検索）` https://example.test/情報検索 情報検索"))
    }

    @Test fun nativeSearchReadingKeepsAClearEndingInShortAsidesAndCompleteClauses() {
        for (source in listOf("情報検索", "（情報検索）", "情報検索をお手伝いします。",
            "調べ物（情報検索、定義の説明など）", "調べ物 (情報検索、定義の説明など)")) {
            val inputs = LamiSupertonicJapaneseText.split(source).map(LamiSupertonicJapaneseText::nativeInput)
            val reading = if (source.startsWith("調べ物")) "じょうほうケンサク" else "じょうほうけんさく"
            assertEquals(source, 1, inputs.count { reading in it })
            assertTrue(source, inputs.none { "ジョウホウケンサク" in it })
        }
        assertEquals("じょうほうケンサク", LamiSupertonicJapaneseText.nativeInput("ジョウホウケンサク"))
    }

    @Test fun nativeSearchToneReadingDoesNotRewriteCodeOrAddresses() {
        val source = "`ジョウホウケンサク` https://example.test/ジョウホウケンサク ジョウホウケンサク"
        assertEquals("`ジョウホウケンサク` https://example.test/ジョウホウケンサク じょうほうケンサク",
            LamiSupertonicJapaneseText.nativeInput(source))
    }

    @Test fun ideaDraftingUsesTheCompleteNativeReadingWithoutChangingTheVisibleWords() {
        for ((source, expected) in listOf("アイデア出し" to "あいであだし。",
            "（アイデア出しなど）" to "（あいであだしなど）",
            "アイデア出しをお手伝いします。" to "あいであだしをお手伝いします。")) {
            assertEquals(source, LamiSupertonicJapaneseText.normalize(source))
            assertEquals(expected, LamiSupertonicJapaneseText.nativeInput(source))
        }
        val protected = "`アイデア出し` https://example.test/アイデア出し アイデア出し。"
        assertEquals("`アイデア出し` https://example.test/アイデア出し あいであだし。",
            LamiSupertonicJapaneseText.nativeInput(protected))
    }

    @Test fun reportedNoisyBoundariesUseTheirCompleteNativeFormsWithoutChangingLayout() {
        for ((source, expected) in listOf("こんにちは！" to "こんにちは。", "こんにちは!" to "こんにちは。",
            "（雑談）" to "雑談。", "(雑談)" to "雑談。", "雑談" to "雑談。",
            "手伝ってほしい作業はありますか？" to "手伝ってほしい作業はありますか？")) {
            assertEquals(source, LamiSupertonicJapaneseText.normalize(source))
            assertEquals(expected, LamiSupertonicJapaneseText.nativeInput(source))
            assertEquals(source, LamiSupertonicJapaneseText.nativeInput(source, useUniDic = false))
        }
        assertEquals(listOf("（雑談）", "、", "（気分転換など）"),
            LamiSupertonicJapaneseText.split("（雑談、気分転換など）"))
        assertEquals("ざつだんあいて", LamiSupertonicJapaneseText.normalize("雑談相手"))
    }

    @Test fun boundaryNoiseReadingsLeaveCodeAndAddressesIntact() {
        val protected = "`てつだって` https://example.test/てつだって てつだってほしい。"
        assertEquals("`てつだって` https://example.test/てつだって 手伝ってほしい。",
            LamiSupertonicJapaneseText.nativeInput(protected))
        for (source in listOf("`こんにちは！`", "`（雑談）`", "https://example.test/雑談")) {
            assertEquals(source, LamiSupertonicJapaneseText.nativeInput(source))
        }
    }

    @Test fun ideaDraftingCannotSplitInsideTheWordAtAStreamingBudgetBoundary() {
        for (budget in listOf(16, 24, 32, 80)) {
            val prefix = "あ".repeat(budget - 3)
            for (word in listOf("アイデア出し", "アイデアだし", "アイデアダシ", "あいであだし")) {
                val text = prefix + word + "など。"
                for (offset in 1 until word.length) assertTrue(LamiSupertonicJapaneseText.splitsReading(text, prefix.length + offset))
                assertTrue(LamiSupertonicJapaneseText.splitsReading(prefix + word.dropLast(1), prefix.length + word.length - 1))
            }
        }
    }

    @Test fun factLabelsKeepTheirCompleteComparedReadingAndPunctuation() {
        for (label in listOf("事実", "事実。", "（事実）", "(事実)", "じじつ", "（じじつ）")) {
            assertEquals(label, listOf("（じじつ）"), LamiSupertonicJapaneseText.split(label))
        }
        assertEquals(listOf("質問に答える (じじつ)", "、", "(ちしきなど)"),
            LamiSupertonicJapaneseText.split("質問に答える (事実、知識など)"))
        assertEquals("じじつを確認します。これはじじつです。事実上の変更はありません。",
            LamiSupertonicJapaneseText.normalize("事実を確認します。これは事実です。事実上の変更はありません。"))
        val prepared = LamiSupertonicJapaneseText.normalize("（例：事実、知識など）")
        assertEquals(prepared, LamiSupertonicJapaneseText.normalize(prepared))
    }

    @Test fun factReadingsAndParticlesStayTogetherAtBothPhraseBudgets() {
        for (budget in listOf(32, 80)) {
            val prefix = "あ".repeat(budget - 1)
            assertTrue(LamiSupertonicJapaneseText.splitsReading(prefix + "事", budget))
            for (suffix in "のをにがはともでへや") {
                val text = prefix + "事実" + suffix + "続き。"
                assertTrue(LamiSupertonicJapaneseText.splitsReading(text, budget))
                assertTrue(LamiSupertonicJapaneseText.splitsReading(text, budget + 1))
                assertFalse(LamiSupertonicJapaneseText.splitsReading(text, budget + 2))
            }
            val manual = "あ".repeat(budget - 2) + "事実を確認します。"
            assertTrue(LamiSupertonicJapaneseText.split(manual).any { "じじつを" in it })
        }
    }

    @Test fun factReadingsLeaveOtherWordsCodeAndUrlsIntact() {
        val source = "史実と実際。`事実` https://example.test/事実 事実。"
        assertEquals("史実と実際。`事実` https://example.test/事実 じじつ。",
            LamiSupertonicJapaneseText.normalize(source))
    }
}
