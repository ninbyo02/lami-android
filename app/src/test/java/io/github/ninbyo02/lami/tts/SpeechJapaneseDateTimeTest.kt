package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.ui.screens.home.splitQwenRealtimeStreamingText
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantStreamingProseForTts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechJapaneseDateTimeTest {
    @Test fun realSpeechWorkerKeepsExpandedDateAndClockCountersWholeAfterEachStreamingUpdate() {
        val bodies = listOf(
            "承知いたしました。**11/29 22:00 の電気を消す予約はキャンセルしました。**",
            "「照明」の消灯を11/29 22:00に予約しました。",
            "予約日は11/29です。",
        )
        for (body in bodies) for (offset in 0..40) for (size in listOf(1, 2, 3, 7, 16, 31)) {
            val source = "あ".repeat(offset) + body
            val worker = JapaneseSpeechStream()
            val spoken = mutableListOf<String>()
            var partial = ""
            var consumed = 0
            var prefix: String? = null
            fun update(text: String, final: Boolean) {
                val chunks = requireNotNull(splitQwenRealtimeStreamingText(text, final, consumed, prefix, shortPhrases = true))
                for (chunk in chunks.texts) {
                    val clean = sanitizeAssistantStreamingProseForTts(chunk, preserveLayout = true)
                    if (clean.isEmpty()) continue
                    val speech = ChatReplyPacing.retainLayout(clean, SpeechTextBuilder.build(clean).trim())
                    for (ready in worker.append(speech)) spoken += planned(ready)
                }
                consumed = chunks.consumedLength
                prefix = text.trimStart().take(consumed)
            }
            for (fragment in source.chunked(size)) { partial += fragment; update(partial, false) }
            update(source, true)
            for (ready in worker.finish()) spoken += planned(ready)
            val expected = SpeechTextBuilder.build(sanitizeAssistantStreamingProseForTts(source, preserveLayout = true))
            assertEquals("$offset/$size: $source => $spoken", meaningful(expected), meaningful(spoken.joinToString("")))
            for (counter in listOf("じゅういちがつ", "にじゅうくにち", "にじゅうにじ", "ぜろふん").filter { it in expected })
                assertTrue("$offset/$size / $counter: $spoken", spoken.any { counter in it })
        }
    }

    @Test fun nativeDatesKeepTheRequestedReadingAndMonthDayWordBoundaries() {
        val source = "「照明」の消灯を11/29 22:00に予約しました。"
        val speech = SpeechTextBuilder.build(source)
        val native = "「照明」の消灯をジュウイチがつ ニジュウクにち にじゅうにじ ゼロふんに予約しました。"
        assertEquals(native, LamiSupertonicJapaneseText.nativeInput(speech))
        assertEquals("ジュウイチがつ ニジュウクにち にじゅうにじ ゼロふんの電気をけす予約はキャンセルしました。",
            LamiSupertonicJapaneseText.nativeInput(SpeechTextBuilder.build("11/29 22:00 の電気を消す予約はキャンセルしました。")))
        assertEquals(SpeechQualityReading.canonical(speech), SpeechQualityReading.canonical(native))
        assertEquals(native, SpeechJapaneseDateTime.nativeCalendarInput(native))
        for (month in 1..12) for (day in 1..31) {
            if (!runCatching { java.time.LocalDate.of(2000, month, day) }.isSuccess) continue
            val text = SpeechJapaneseDateTime.render("${month}月${day}日です。")
            assertTrue(text, SpeechJapaneseDateTime.hasCalendarReading(text))
            val input = SpeechJapaneseDateTime.nativeCalendarInput(text)
            assertEquals(text, SpeechQualityReading.canonical(text), SpeechQualityReading.canonical(input))
            assertTrue(input, input.contains("がつ "))
        }
        val calendar = "じゅういちがつにじゅうくにち"
        val protected = "`$calendar` https://example.test/$calendar"
        assertEquals(protected, SpeechJapaneseDateTime.nativeCalendarInput(protected))
        assertFalse(SpeechJapaneseDateTime.hasCalendarReading(protected))
        for (text in listOf("にじゅうにじぜろふんです。", "じゅういちがつ", "にじゅうくにち", "情報検索"))
            assertFalse(text, SpeechJapaneseDateTime.hasCalendarReading(text))
    }

    @Test fun aShortTimestampAndItsParticleKeepTheirContextAcrossSynthesisAndTransportBoundaries() {
        val source = "11/29 22:00 の電気を消す予約はキャンセルしました。"
        val speech = SpeechTextBuilder.build(source)
        val timestamp = "じゅういちがつにじゅうくにち にじゅうにじぜろふん の"
        assertTrue(speech, speech.startsWith(timestamp))
        assertTrue(planned(source).toString(), planned(source).any { timestamp in it })
        val worker = JapaneseSpeechStream()
        val first = worker.append("じゅういちがつにじゅうくにち にじゅうにじぜろふん")
        assertTrue(first.toString(), first.isEmpty())
        val next = worker.append(" の電気を消す予約はキャンセルしました。", final = true)
        assertEquals(timestamp.replace(" の", " の電気を消す予約はキャンセルしました。"), next.joinToString(""))
    }

    @Test fun shortReservationDatesHaveTheRequestedMonthAndDayInLiveAndReplaySpeech() {
        val source = "「照明」の消灯を11/29 21:30に予約しました。"
        val expected = "「照明」の消灯をじゅういちがつにじゅうくにち にじゅういちじさんじゅっぷんに予約しました。"
        for (text in listOf(source, source.replace("11/29 21:30", "１１／２９　２１：３０"))) {
            assertEquals(text, expected, SpeechTextBuilder.build(text))
            assertEquals(text, expected, LamiSupertonicJapaneseText.normalize(text))
            assertEquals(expected, SpeechJapaneseDateTime.render(expected))
            assertEquals(meaningful(expected), meaningful(planned(text).joinToString("")))
        }
        for (text in listOf("予約日は11/29です。", "今日は11/29です。", "11/29の予定です。"))
            assertTrue(text, SpeechJapaneseDateTime.render(text).contains("じゅういちがつにじゅうくにち"))
    }

    @Test fun everyValidShortCalendarDateAgreesWithItsJapaneseWrittenForm() {
        for (month in 1..12) for (day in 1..31) {
            if (!runCatching { java.time.LocalDate.of(2000, month, day) }.isSuccess) continue
            val expected = SpeechJapaneseDateTime.render("${month}月${day}日")
            assertEquals("$month/$day", "予定日は${expected}です。", SpeechJapaneseDateTime.render("予定日は$month/$day" + "です。"))
            assertEquals("$month/$day 09:00", "$expected くじぜろふんです。", SpeechJapaneseDateTime.render("$month/$day 09:00です。"))
        }
    }

    @Test fun shortDatesDoNotRewriteFractionsVersionsUrlsCodeOrInvalidCalendarValues() {
        for (text in listOf("11/29", "値は1/2 + 3/4です。", "分数は11/29です。", "比率は11/29 21:30です。",
            "`11/29 21:30`", "https://example.test/11/29/21:30", "build11/29", "11/29/2026",
            "Meeting on 11/29 21:30.", "日付:13/29", "予約日:2/30", "11/29 25:00"))
            assertEquals(text, text, SpeechJapaneseDateTime.render(text))
    }

    @Test fun nativeClocksKeepNumberAndCounterGroupsAndJoinTheJapaneseEnding() {
        for ((source, expected) in listOf(
            "17時37分 です。" to "ジュウシチじ サンジュウナナふんです。",
            "17時37分28秒です。" to "ジュウシチじ サンジュウナナふん ニジュウハチびょうです。",
            "04:08:09です。" to "ヨじ ハッぷん キュウびょうです。",
            "7時00分です。" to "しちジ ゼロふんです。",
            "22時00分です。" to "にじゅうにじ ゼロふんです。")) {
            val speech = SpeechTextBuilder.build(source)
            assertTrue(source, SpeechJapaneseDateTime.hasClockReading(speech))
            assertEquals(source, expected, SpeechJapaneseDateTime.nativeClockInput(speech))
            assertEquals(source, expected, LamiSupertonicJapaneseText.nativeInput(speech))
            assertEquals(expected, SpeechJapaneseDateTime.nativeClockInput(expected))
            assertEquals(speech, LamiSupertonicJapaneseText.nativeInput(speech, useUniDic = false))
            assertEquals(SpeechQualityReading.canonical(speech), SpeechQualityReading.canonical(expected))
        }
    }

    @Test fun nativeClockGroupingPreservesEveryValidHourMinuteAndSecondAndProtectsOtherText() {
        for (hour in 0..24) for (minute in 0..59) {
            if (hour == 24 && minute != 0) continue
            val text = "${hour}時${minute}分${minute}秒です。"
            val speech = SpeechJapaneseDateTime.render(text)
            val native = SpeechJapaneseDateTime.nativeClockInput(speech)
            assertEquals(text, SpeechQualityReading.canonical(speech), SpeechQualityReading.canonical(native))
            assertTrue(text, native.contains(" "))
        }
        val clock = "じゅうしちじさんじゅうななふん"
        val protected = "`$clock` https://example.test/$clock"
        assertEquals(protected, SpeechJapaneseDateTime.nativeClockInput(protected))
        assertFalse(SpeechJapaneseDateTime.hasClockReading(protected))
        for (text in listOf("7時間10分です。", "25:00", "23:59:60", "2026年11月29日", "情報検索", "半径25メートルです。"))
            assertFalse(text, SpeechJapaneseDateTime.hasClockReading(SpeechJapaneseDateTime.render(text)))
    }

    private val months = "いちがつ にがつ さんがつ しがつ ごがつ ろくがつ しちがつ はちがつ くがつ じゅうがつ じゅういちがつ じゅうにがつ".split(' ')
    private val days = ("ついたち ふつか みっか よっか いつか むいか なのか ようか ここのか とおか " +
        "じゅういちにち じゅうににち じゅうさんにち じゅうよっか じゅうごにち じゅうろくにち じゅうしちにち " +
        "じゅうはちにち じゅうくにち はつか にじゅういちにち にじゅうににち にじゅうさんにち にじゅうよっか " +
        "にじゅうごにち にじゅうろくにち にじゅうしちにち にじゅうはちにち にじゅうくにち さんじゅうにち さんじゅういちにち").split(' ')
    private val hours = ("れいじ いちじ にじ さんじ よじ ごじ ろくじ しちじ はちじ くじ じゅうじ " +
        "じゅういちじ じゅうにじ じゅうさんじ じゅうよじ じゅうごじ じゅうろくじ じゅうしちじ " +
        "じゅうはちじ じゅうくじ にじゅうじ にじゅういちじ にじゅうにじ にじゅうさんじ にじゅうよじ").split(' ')
    private val minutes = ("ぜろふん いっぷん にふん さんぷん よんぷん ごふん ろっぷん ななふん はっぷん きゅうふん " +
        "じゅっぷん じゅういっぷん じゅうにふん じゅうさんぷん じゅうよんぷん じゅうごふん じゅうろっぷん じゅうななふん じゅうはっぷん じゅうきゅうふん " +
        "にじゅっぷん にじゅういっぷん にじゅうにふん にじゅうさんぷん にじゅうよんぷん にじゅうごふん にじゅうろっぷん にじゅうななふん にじゅうはっぷん にじゅうきゅうふん " +
        "さんじゅっぷん さんじゅういっぷん さんじゅうにふん さんじゅうさんぷん さんじゅうよんぷん さんじゅうごふん さんじゅうろっぷん さんじゅうななふん さんじゅうはっぷん さんじゅうきゅうふん " +
        "よんじゅっぷん よんじゅういっぷん よんじゅうにふん よんじゅうさんぷん よんじゅうよんぷん よんじゅうごふん よんじゅうろっぷん よんじゅうななふん よんじゅうはっぷん よんじゅうきゅうふん " +
        "ごじゅっぷん ごじゅういっぷん ごじゅうにふん ごじゅうさんぷん ごじゅうよんぷん ごじゅうごふん ごじゅうろっぷん ごじゅうななふん ごじゅうはっぷん ごじゅうきゅうふん").split(' ')
    private fun fullWidth(text: String) = text.map { if (it in '0'..'9') (it.code + 0xFEE0).toChar() else it }.joinToString("")
    private fun meaningful(text: String) = text.filter(Char::isLetterOrDigit)
    private fun planned(text: String) = LamiSupertonicJapaneseText.split(SpeechTextBuilder.build(text))

    @Test fun sensorScreenshotDatesUseExplicitReadingsInBothSpeechPaths() {
        val source = "取得時刻：2026年11月28日 22時55分41秒\nセンサー記録：2026年11月28日 21時45分14秒"
        val expected = "取得時刻：ニセンニジュウロクネンじゅういちがつにじゅうはちにち にじゅうにじごじゅうごふんよんじゅういちびょう\n" +
            "センサー記録：ニセンニジュウロクネンじゅういちがつにじゅうはちにち にじゅういちじよんじゅうごふんじゅうよんびょう"
        assertEquals(expected, SpeechTextBuilder.build(source))
        assertEquals(expected, LamiSupertonicJapaneseText.normalize(source))
        assertEquals(expected, SpeechJapaneseDateTime.render(fullWidth(source)))
        assertEquals(expected, SpeechJapaneseDateTime.render(expected))
        assertEquals(meaningful(expected), meaningful(planned(source).joinToString("")))
        assertEquals(expected, SpeechTextBuilder.build(source.replace("日 ", "日")))
    }

    @Test fun allCalendarMonthsAndDaysUseCalendarRatherThanIntegerReadings() {
        for ((index, reading) in months.withIndex()) {
            val source = "${index + 1}月"
            assertEquals(source, reading, SpeechJapaneseDateTime.render(source))
            assertEquals(source, reading, SpeechJapaneseDateTime.render(fullWidth(source)))
        }
        for ((index, reading) in days.withIndex()) {
            val source = "1月${index + 1}日"
            assertEquals(source, "いちがつ$reading", SpeechJapaneseDateTime.render(source))
            assertEquals(source, "いちがつ$reading", SpeechJapaneseDateTime.render(fullWidth(source)))
        }
    }

    @Test fun allClockHoursAndMinutesHaveTheirOwnCounterReadings() {
        for ((hour, reading) in hours.withIndex()) {
            assertEquals("$hour 時", reading, SpeechJapaneseDateTime.render("${hour}時"))
            assertEquals("$hour:00", reading + "ぜろふん", SpeechJapaneseDateTime.render("${hour.toString().padStart(2, '0')}:00"))
        }
        for ((minute, reading) in minutes.withIndex()) {
            val source = "${minute.toString().padStart(2, '0')}分"
            assertEquals(source, reading, SpeechJapaneseDateTime.render(source))
            assertEquals(source, reading, SpeechJapaneseDateTime.render(fullWidth(source)))
            assertEquals(source, "よじ$reading", SpeechJapaneseDateTime.render("04:${minute.toString().padStart(2, '0')}"))
        }
        for ((source, expected) in listOf("0秒" to "ぜろびょう", "4秒" to "よんびょう", "7秒" to "ななびょう", "9秒" to "きゅうびょう",
            "14秒" to "じゅうよんびょう", "17秒" to "じゅうななびょう", "19秒" to "じゅうきゅうびょう", "59秒" to "ごじゅうきゅうびょう"))
            assertEquals(source, expected, SpeechJapaneseDateTime.render(source))
    }

    @Test fun yearsLeapDatesAndEraDatesPreserveTheirValues() {
        for ((source, expected) in listOf("4年" to "ヨネン", "14年" to "ジュウヨネン", "2000年" to "ニセンネン",
            "2024年" to "ニセンニジュウヨネン", "2026年" to "ニセンニジュウロクネン", "3000年" to "サンゼンネン",
            "6000年" to "ロクセンネン", "8000年" to "ハッセンネン", "2024/02/29" to "ニセンニジュウヨネンにがつにじゅうくにち",
            "令和6年2月29日" to "令和ロクネンにがつにじゅうくにち"))
            assertEquals(source, expected, SpeechJapaneseDateTime.render(source))
        for (source in listOf("2026/02/29", "2026年2月30日", "令和7年2月29日"))
            assertEquals(source, source, SpeechJapaneseDateTime.render(source))
    }

    @Test fun theFirstOfTheMonthAndOneDayDurationsStayDistinct() {
        for ((source, expected) in listOf("4月1日" to "しがつついたち", "今月の1日" to "今月のついたち",
            "11月の1日" to "じゅういちがつのついたち", "1日付" to "ついたち付",
            "今日は1日です。" to "今日はついたちです。", "1日間" to "いちにち間", "1日中" to "いちにち中",
            "1日あたり" to "いちにちあたり", "1日に2回" to "いちにちに2回", "1時間" to "1時間",
            "7時間" to "7時間", "17日、00分" to "じゅうしちにち、ぜろふん"))
            assertEquals(source, expected, SpeechJapaneseDateTime.render(source))
    }

    @Test fun technicalValuesRatiosFractionsAndInvalidTokensAreNotGuessed() {
        for (source in listOf("`2026年11月28日 22:55`", "https://example.test/2026/11/28", "build2026-11-28", "A17日",
            "比率は4:08です。", "4:08の比", "25:00", "24:01", "23:59:60", "2026/13/28", "2026/11-28", "0分の1",
            "0.00分", "1,00分", "117日、100分、000分", "Meeting at 04:08.", "Tomorrow is 2026-11-28."))
            assertEquals(source, source, SpeechJapaneseDateTime.render(source))
        assertEquals("取得時刻:ニセンニジュウロクネンじゅういちがつにじゅうはちにち", SpeechJapaneseDateTime.render("取得時刻:2026年11月28日"))
    }

    @Test fun expandedCountersAreNotCutAtTheSynthesisLimit() {
        val source = "2026年11月28日22時55分41秒"
        val words = listOf("ニセンニジュウロクネン", "じゅういちがつ", "にじゅうはちにち", "にじゅうにじ", "ごじゅうごふん", "よんじゅういちびょう")
        for (offset in 0..88) {
            val text = "あ".repeat(offset) + source + "です。"
            val pieces = planned(text)
            assertEquals("$offset: $pieces", meaningful(SpeechTextBuilder.build(text)), meaningful(pieces.joinToString("")))
            for (word in words) assertTrue("$offset / $word: $pieces", pieces.any { word in it })
        }
    }

    @Test fun streamingPartitionsReadEveryDateAndTimeExactlyOnce() {
        val bodies = listOf("記録は2026年11月28日22時55分41秒です。", "日付は2027年4月1日、時刻は7時08分09秒です。",
            "記録は2026/11/28 22:55:41です。", "記録は２０２６年１１月２８日２２時５５分４１秒です。",
            "予約は11/29 21:30に設定しました。", "日付は11/29です。", "予約は１１／２９　２１：３０に設定しました。",
            "今日は11/29です。", "予約日は11/29です。", "11/29の予定です。")
        for (body in bodies) for (offset in 0..40) for (size in listOf(1, 2, 3, 7, 16, 31)) {
            val source = "あ".repeat(offset) + body
            var partial = ""
            var consumed = 0
            var prefix: String? = null
            val spoken = mutableListOf<String>()
            fun update(text: String, final: Boolean) {
                val chunks = requireNotNull(splitQwenRealtimeStreamingText(text, final, consumed, prefix, shortPhrases = true))
                for (chunk in chunks.texts) spoken += planned(chunk)
                consumed = chunks.consumedLength
                prefix = text.trimStart().take(consumed)
            }
            for (fragment in source.chunked(size)) { partial += fragment; update(partial, false) }
            update(source, true)
            val count = spoken.size
            update(source, true)
            assertEquals(count, spoken.size)
            assertEquals("$offset/$size: $source => $spoken", meaningful(SpeechTextBuilder.build(source)), meaningful(spoken.joinToString("")))
            assertFalse(spoken.joinToString(""), spoken.any { phrase -> phrase.any(Char::isDigit) })
        }
    }

    @Test fun rawNumericUnitsAndIncompleteClocksWaitForTheirSuffix() {
        for (source in listOf("2026年11月28日", "22時55分41秒", "22:55:41", "２０２６年１１月２８日", "11/29 21:30")) {
            for (boundary in 1 until source.length)
                assertTrue("$source/$boundary", SpeechJapaneseDateTime.splitsReading(source, boundary))
        }
        val stream = JapaneseSpeechStream()
        assertEquals(emptyList<String>(), stream.append("22:"))
        assertEquals(emptyList<String>(), stream.append("55"))
        assertEquals(listOf("22:55です。"), stream.append("です。"))
    }

    @Test fun yearReadingsRetainTheirNumberAndSurroundingParticles() {
        for ((source, expected) in listOf("に1年" to "にイチネン", "に4年" to "にヨネン", "に14年" to "にジュウヨネン",
            "に1000年" to "にセンネン", "に1904年" to "にセンキュウヒャクヨネン", "に2026年" to "にニセンニジュウロクネン",
            "に2027年" to "にニセンニジュウナナネン", "に9999年" to "にキュウセンキュウヒャクキュウジュウキュウネン")) {
            assertEquals(source, "予定は" + expected + "です。", SpeechJapaneseDateTime.render("予定は" + source + "です。"))
        }
        val hiragana = "にせんにじゅうろくねん"
        assertEquals(hiragana, SpeechJapaneseDateTime.render(hiragana))
        assertEquals("ねん。", SpeechJapaneseDateTime.render("ねん。"))
    }
}
