package io.github.ninbyo02.lami.tts

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LamiSupertonicProsodyTest {
    @Test fun calendarDatesUseTheComparedClearSettingAtTheCommonPace() {
        for (source in listOf("予約日は11/29です。", "「照明」の消灯を11/29 22:00に予約しました。", "予定は4月1日です。")) {
            val speech = SpeechTextBuilder.build(source)
            val prosody = LamiSupertonicProsody.forText(speech)
            assertEquals(source, 7, prosody.denoiseSteps)
            assertEquals(source, 1f, prosody.speed, 0f)
            assertEquals(source, 1f, prosody.gain, 0f)
        }
    }
    @Test fun clockReadoutsUseTheComparedQualityAtTheCommonSpeedAndGain() {
        for (source in listOf("17時37分 です。", "17時37分28秒です。", "04:08:09です。", "7時00分です。")) {
            val text = SpeechTextBuilder.build(source)
            assertEquals(SupertonicPhraseProsody(1f, 1f, 7), LamiSupertonicProsody.forText(text))
            assertEquals(SupertonicPhraseProsody(1f, 1f), LamiSupertonicProsody.forText(text, enabled = false))
        }
    }

    @Test fun explicitMeterQuantitiesUseTheComparedQualityWithoutChangingSpeedOrGain() {
        for (number in listOf("じゅうろく", "にじゅうご", "さんじゅうさん", "にせん")) {
            val text = "半径およそ${number}メートルです。"
            assertEquals(SupertonicPhraseProsody(1f, 1f, 7), LamiSupertonicProsody.forText(text))
            assertEquals(SupertonicPhraseProsody(1f, 1f), LamiSupertonicProsody.forText(text, enabled = false))
        }
        assertEquals(SupertonicPhraseProsody(1f, 1f), LamiSupertonicProsody.forText("長さの単位はメートルです。"))
    }

    @Test fun ideaDraftingKeepsTheCommonDeliveryWithItsClearNativeQuality() {
        for (text in listOf("アイデア出し", "（アイデア出しなど）", "アイデア出しをお手伝いします。",
            "アイデアだし", "アイデアダシ", "あいであだし")) {
            assertEquals(SupertonicPhraseProsody(1f, 1f, 7), LamiSupertonicProsody.forText(text))
            assertEquals(SupertonicPhraseProsody(1f, 1f), LamiSupertonicProsody.forText(text, enabled = false))
        }
    }

    @Test fun theComparedWordsKeepTheirSelectedSynthesisSettings() {
        val assets = listOf(File("src/androidTest/assets/tts"), File("app/src/androidTest/assets/tts")).first { it.isDirectory }
        val words = assets.resolve("terms.tsv").readLines().drop(1).filter(String::isNotBlank).map { it.split('\t')[1] }
        assertEquals(21, words.size)
        for (word in words) for (source in listOf(word, "$word。", "（$word）", "($word)")) {
            for (phrase in LamiSupertonicJapaneseText.split(source)) {
                val expected = SupertonicPhraseProsody(1f, 1f, denoiseSteps = if (word in listOf("歴史", "科学", "要約", "メール", "憂鬱", "描写")) 7 else null)
                assertEquals(source, expected, LamiSupertonicProsody.forText(phrase))
            }
        }
    }

    @Test fun depictionUsesItsComparedQualityWithoutChangingTheCommonDelivery() {
        for (text in listOf("描写", "びょうしゃ", "（びょうしゃ）", "風景をびょうしゃします。",
            "私は設定に基づいたびょうしゃや情報補完のお手伝いができます。"))
            assertEquals(text, SupertonicPhraseProsody(1f, 1f, 7), LamiSupertonicProsody.forText(text))
        assertEquals(SupertonicPhraseProsody(1f, 1f), LamiSupertonicProsody.forText("よろしければ"))
        assertEquals(SupertonicPhraseProsody(1f, 1f), LamiSupertonicProsody.forText("描写", enabled = false))
    }

    @Test fun prefixedConditionalKeepsBaWithTheComparedQualityAndCommonDelivery() {
        for (text in listOf("もしよろしければ", "もしよろしければ。", "もしよろしければ教えてください。"))
            assertEquals(text, SupertonicPhraseProsody(1f, 1f, 7), LamiSupertonicProsody.forText(text))
        assertEquals(SupertonicPhraseProsody(1f, 1f), LamiSupertonicProsody.forText("よろしければ"))
        assertEquals(SupertonicPhraseProsody(1f, 1f), LamiSupertonicProsody.forText("もしよろしければ", enabled = false))
    }

    @Test fun connectedGloomKeepsItsComparedQualityWithTheSameDeliveryAsOtherPhrases() {
        for ((source, control) in listOf("ユウうつについてお話しします。" to "予定についてお話しします。",
            "少しユウうつな気分です。" to "少し残念な気分です。", "ユウうつですか？" to "元気ですか？",
            "安心してユウうつな気分について話してください。" to "安心して気分について話してください。")) {
            val profile = LamiSupertonicProsody.forText(source)
            assertEquals(LamiSupertonicProsody.forText(control).copy(denoiseSteps = 7), profile)
        }
    }

    @Test fun statementsQuestionsGreetingsAndExclamationsShareOneDelivery() {
        val bright = LamiSupertonicProsody.forText("いいですね！")
        val plain = LamiSupertonicProsody.forText("今日の予定を確認します。")
        val question = LamiSupertonicProsody.forText("何から始めましょうか？")
        assertEquals(plain.speed, bright.speed)
        assertEquals(plain.speed, question.speed)
        assertEquals(plain.gain, bright.gain)
        assertEquals(plain.gain, question.gain)
        assertEquals(bright, LamiSupertonicProsody.forText("こんにちは！"))
        assertEquals(question, LamiSupertonicProsody.forText("「何から始めましょうか？」"))
    }

    @Test fun transitionsDoNotChangeTheDeliveryInTheMiddleOfAReply() {
        val focus = LamiSupertonicProsody.forText("まずは予定を確認して")
        val follow = LamiSupertonicProsody.forText("それから一緒に進めましょう。")
        assertEquals(focus.speed, follow.speed)
        assertEquals(focus.gain, follow.gain)
        assertEquals(focus, LamiSupertonicProsody.forText("安心してください。"))
    }

    @Test fun cachedOpeningsHaveTheSameProfileAfterOtherPhrases() {
        for (opening in listOf("こんにちは。", "こんにちは！", "はい")) {
            val first = LamiSupertonicProsody.forText(opening)
            LamiSupertonicProsody.forText("お気軽にご相談ください。")
            LamiSupertonicProsody.forText("次に進みましょうか？")
            assertEquals(first, LamiSupertonicProsody.forText(opening))
        }
    }

    @Test fun gainPreservesZeroEdgesAndNeverAmplifiesOrClips() {
        val data = floatArrayOf(0f, -1f, -.5f, .1f, .5f, 1f, 0f)
        for (text in listOf("はい", "いいですね！", "何かありますか？", "まずは進めます。", "それから続けます。", "安心してください。", "説明します。")) {
            val profile = LamiSupertonicProsody.forText(text)
            val actual = profile.applyGain(data.copyOf())
            assertEquals(0f, actual.first(), 0f)
            assertEquals(0f, actual.last(), 0f)
            for (i in data.indices) assertTrue(kotlin.math.abs(actual[i]) <= kotlin.math.abs(data[i]))
        }
    }

    @Test fun streamingBlockBoundariesDoNotChangeTheGain() {
        val data = FloatArray(101) { (it - 50) / 50f }
        val profile = LamiSupertonicProsody.forText("安心してお使いください。")
        val whole = profile.applyGain(data.copyOf())
        val streamed = data.toList().chunked(7).flatMap { profile.applyGain(it.toFloatArray()).toList() }.toFloatArray()
        assertArrayEquals(whole, streamed, 0f)
    }

    @Test fun restsAndExampleLabelsKeepTheirExistingSettings() {
        for (text in listOf("", "\n", "\n\n", "、", "たとえば。"))
            assertEquals(SupertonicPhraseProsody(1f, 1f), LamiSupertonicProsody.forText(text))
    }

    @Test fun otherVoiceProfilesRetainTheirOriginalSettings() {
        for (text in listOf("いいですね！", "何から始めましょうか？", "安心してください。"))
            assertEquals(SupertonicPhraseProsody(1f, 1f), LamiSupertonicProsody.forText(text, enabled = false))
    }

    @Test fun politeEndingsUseShortQualitySynthesisWithoutSlowingLongClausesOrQuestions() {
        assertEquals(7, LamiSupertonicProsody.forText("お手伝いします。").denoiseSteps)
        assertEquals(7, LamiSupertonicProsody.forText("いつでも始められます。").denoiseSteps)
        assertEquals(null, LamiSupertonicProsody.forText("こんにちは！").denoiseSteps)
        assertEquals(null, LamiSupertonicProsody.forText("何かお手伝いできることはありますか？").denoiseSteps)
        assertEquals(null, LamiSupertonicProsody.forText("確認します？").denoiseSteps)
        assertEquals(null, LamiSupertonicProsody.forText("こちらの詳しい情報を調べてから改めてご説明します。").denoiseSteps)
    }

    @Test fun historyKeepsTheSameQualityInBareAndParentheticalLabels() {
        for (text in listOf("れきし", "（れきし）", "れきし。", "レキシ"))
            assertEquals(SupertonicPhraseProsody(1f, 1f, 7), LamiSupertonicProsody.forText(text))
    }
}
