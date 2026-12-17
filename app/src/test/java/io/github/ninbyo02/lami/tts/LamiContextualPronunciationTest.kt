package io.github.ninbyo02.lami.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LamiContextualPronunciationTest {
    @Test fun peopleOnAnEmptyRoadUseTheContextualReading() {
        val sentence = "人気のない道を歩きました。"
        assertEquals("ひとけのない道を歩きました。", LamiContextualPronunciation.render(sentence))
        assertEquals("ヒトケのない道を歩きました。", LamiSupertonicJapaneseText.nativeInput(sentence))
        assertEquals("ひとけのない道", LamiContextualPronunciation.render("人気のない道"))
        assertEquals("人気のない道具を片づけます。", LamiContextualPronunciation.render("人気のない道具を片づけます。"))
        assertEquals("人気のある道です。", LamiContextualPronunciation.render("人気のある道です。"))
        val stream = JapaneseSpeechStream(protectMorphology = false)
        assertEquals(emptyList<String>(), stream.append("人気のない道"))
        assertEquals(listOf(sentence), stream.append("を歩きました。", final = true))
    }

    @Test fun resolvesReadingsFromStageFoodPlaceAndWritingCues() {
        val cases = mapOf(
            "舞台の上手から出ます。" to "舞台のかみてから出ます。",
            "ステージの下手側に照明を置きます。" to "ステージのしもて側に照明を置きます。",
            "舞台上手から下手へ移動します。" to "舞台かみてからしもてへ移動します。",
            "舞台の上手" to "舞台のかみて",
            "お茶と最中を出します。" to "お茶ともなかを出します。",
            "最中を買って帰ります。" to "もなかを買って帰ります。",
            "最中を配ります。" to "もなかを配ります。",
            "生鮮品などの生物を冷蔵庫に入れます。" to "生鮮品などのなまものを冷蔵庫に入れます。",
            "廃駅には人気がなかった。" to "廃駅にはひとけがなかった。",
            "周囲に人気がなく静かです。" to "周囲にひとけがなく静かです。",
            "メモを一行ずつ読みます。" to "メモをいちぎょうずつ読みます。",
            "第一行目に題名を書いてください。" to "第いちぎょう目に題名を書いてください。",
        )
        for ((source, expected) in cases) assertEquals(source, expected, LamiContextualPronunciation.render(source))
    }

    @Test fun retainsOrdinaryReadingsCompoundsAndLiteralText() {
        val cases = listOf(
            "舞台の上手な使い方を学びます。", "舞台で上手に踊ります。", "彼は下手です。",
            "作業の真っ最中にお茶を飲みます。", "舞台の説明をする最中に休憩します。", "試合の最中を配信します。",
            "夏は池の生物を観察します。", "研究用の生物を冷蔵します。", "冷蔵庫の微生物を調べます。",
            "この店は人気がなく閉店しました。", "この店は大人気です。", "夜の公園の人気がない理由です。",
            "観光客の一行が到着しました。", "人気順の一行日記です。", "上手、最中、生物、人気、一行。",
            "`舞台の上手から`をそのまま入力します。", "https://example.test/お茶と最中を配る を開きます。",
            "`お茶と`最中を説明します。", "お茶の話です。作業の最中に聞きました。",
        )
        for (source in cases) assertEquals(source, source, LamiContextualPronunciation.render(source))
    }

    @Test fun suppliesTheSameContextToLight5SystemSpeechAndTheSourceReference() {
        val cases = mapOf(
            "舞台の上手から出ます。" to Pair("舞台のかみて", "カ|ミ|テ"),
            "お茶と最中を出します。" to Pair("お茶ともなか", "モ|ナ|カ"),
            "夏は生物を冷蔵します。" to Pair("夏はなまもの", "ナ|マ|モ|ノ"),
            "文章を一行だけ書きます。" to Pair("文章をいちぎょう", "イ|チ|ギョ|オ"),
        )
        for ((source, expected) in cases) {
            assertTrue(source, LamiSupertonicJapaneseText.nativeInput(source).contains(expected.first))
            assertTrue(source, SpeechTextBuilder.build(source, replacePlaceNames = true).contains(expected.first))
            assertEquals(source, source, SpeechTextBuilder.build(source))
            assertTrue(source, SpeechQualityReading.reading(source)?.contains(expected.second) == true)
        }
        val source = "舞台の上手から出ます。"
        assertNotEquals(SpeechQualityReading.reading(source), SpeechQualityReading.reading(source, strict = false))
    }

    @Test fun keepsTheDisambiguatingWordsAcrossStreamingAndSynthesisParts() {
        val fragments = listOf(
            listOf("舞台の ", "上手", "か", "ら出ます。"),
            listOf("お茶と", "最中", "を出します。"),
            listOf("夏は", "生", "物を冷", "蔵します。"),
            listOf("原稿を", "一行", "だ", "け書きます。"),
            listOf("最", "中を", "買います。"),
        )
        for (parts in fragments) {
            val source = parts.joinToString("")
            val worker = JapaneseSpeechStream(protectMorphology = false)
            assertEquals(source, listOf(source), parts.flatMapIndexed { index, part ->
                worker.append(part, final = index == parts.lastIndex)
            })
        }
        val phrase = "舞台の上手から出ます。"
        val transport = "あ".repeat(28) + phrase
        val chunks = QwenRealtimePhrasePolicy.split(transport, shortPhrases = true)
        assertEquals(transport, chunks.joinToString(""))
        assertTrue(chunks.any { "舞台の上手から" in it })
        val synthesis = LamiSupertonicJapaneseText.split("あ".repeat(76) + phrase)
            .map { LamiSupertonicJapaneseText.nativeInput(it) }
        assertTrue(synthesis.any { "舞台のかみてから" in it })
        assertTrue(synthesis.all { it.codePointCount(0, it.length) <= VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS })
    }
}
