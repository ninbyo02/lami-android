package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.JapaneseSpeechStream
import io.github.ninbyo02.lami.tts.QwenRealtimePhrasePolicy
import io.github.ninbyo02.lami.tts.SpeechTextBuilder
import io.github.ninbyo02.lami.tts.SpeechUnits
import org.junit.Assert.*
import org.junit.Test

class SpeechSemanticsRegressionTest {
    @Test fun laterJapaneseProseCannotRevisePreviouslyCommittedUnits() {
        val source = "The measured weight is 5㎏ and temperature is -２．５°Cです。"
        verify(source, SpeechTextBuilder.build(sanitizeAssistantTextForTts(source, true)))
        for (offset in 25..35) {
            val edge = "a".repeat(offset) + " -２．５°Cです。"
            verify(edge, SpeechTextBuilder.build(sanitizeAssistantTextForTts(edge, true)))
        }
        val identifier = "a".repeat(33) + "1です。"
        verify(identifier, identifier)
        assertEquals("温度は", assistantStreamingSpeechText("温度は-２．５°", false))
        assertEquals("温度はマイナス2.5度", assistantStreamingSpeechText("温度は-２．５°C", true))
    }

    @Test fun unitsRemainAudibleInWholeAndStreamedSpeech() {
        for ((source, spoken) in listOf(
            "重さは5㎏です。" to "重さは5キログラムです。",
            "水を100㎖入れます。" to "水を100ミリリットル入れます。",
            "角度は30°です。" to "角度は30度です。",
            "温度は77℉です。" to "温度は77度（華氏）です。",
            "温度は30℃です。" to "温度は30度です。",
            "温度は30°Cです。" to "温度は30度です。",
            "温度は77°Fです。" to "温度は77度（華氏）です。",
            "温度は77° Ｆです。" to "温度は77度（華氏）です。",
            "長さは5㍍です。" to "長さは5メートルです。",
            "面積は20㎡です。" to "面積は20平方メートルです。",
            "容量は1㎥です。" to "容量は1立方メートルです。",
        )) {
            assertEquals(spoken, SpeechTextBuilder.build(sanitizeAssistantTextForTts(source, true)))
            verify(source, spoken)
        }
        assertEquals("重さは5kgです。", sanitizeAssistantTextForTts("重さは5kgです。"))
        assertEquals("Tomorrow's temperature is 18°C.", SpeechTextBuilder.build("Tomorrow's temperature is 18°C."))
        assertEquals("機種はA18℃Xです。", SpeechTextBuilder.build("機種はA18℃Xです。"))
        assertEquals("確認します。", sanitizeAssistantTextForTts("確認します。😊✨"))
    }

    @Test fun unitExpansionDoesNotChangeCodeLengthClassificationOrUrlDestinations() {
        val raw = "`㎏㎏㎏㎏㎏` https://example.test/㎏"
        assertEquals(raw, SpeechUnits.render(raw))
        verify("単位は`㎏㎏㎏㎏㎏`です。", "単位は" + "キログラム".repeat(5) + "です。")
        verify("[資料](https://example.test/㎏)を確認します。", "資料を確認します。")
    }

    @Test fun literalListMarkersInsideCodeCannotCloseTheActiveFence() {
        for ((fence, code) in listOf("```" to "- ```", "```" to "1. ```", "~~~" to "+ ~~~", "```" to "> ```")) {
            verify("前の説明です。\n${fence}text\n$code\n読まないコードです。\n$fence\n後ろの説明です。",
                "前の説明です。後ろの説明です。")
        }
        verify("前の説明。\n> ```text\n> - ```\n> 読まないコード。\n> ```\n後の説明。", "前の説明。後の説明。")
    }

    @Test fun longInlineCodeHasTheSameReadingAsTheReplayButton() {
        val source = "設定は`some_very_long_variable_name_that_exceeds_thirtytwo_characters`です。"
        assertEquals("設定はコードです。", SpeechTextBuilder.build(source))
        verify(source, "設定はコードです。")
        verify("設定は``some_very_long_variable_name_that_exceeds_thirtytwo_characters``です。", "設定はコードです。")
        val raw = "`" + "a".repeat(80) + "`"
        val bounded = QwenRealtimePhrasePolicy.split(raw, shortPhrases = true)
        assertEquals(raw, bounded.joinToString(""))
        assertTrue(bounded.all { it.codePointCount(0, it.length) <= QwenRealtimePhrasePolicy.MAX_CODE_POINTS })
    }

    @Test fun inlineFunctionsCommandsUrlsAndShortIdentifiersKeepTheirExistingMeaning() {
        for (code in listOf("name", "getValue()", "https://example.test/path", "git status", "abcdefghijklmnopqrstuvwxyz argument", "first\nsecond",
            "[x](http://a)", "x[0]")) {
            val source = "操作は`$code`です。"
            verify(source, SpeechTextBuilder.build(sanitizeAssistantTextForTts(source, true)))
        }
        for (offset in 25..33) {
            val source = "あ".repeat(offset) + "`name`です。"
            verify(source, "あ".repeat(offset) + "ネームです。")
        }
    }

    @Test fun aClosingBacktickRunIsConfirmedBeforeItsSpeechIsCommitted() {
        assertEquals("設定は", assistantStreamingSpeechText("設定は`name`", false))
        assertEquals("設定は", assistantStreamingSpeechText("設定は`name``", false))
        assertEquals("設定はname", SpeechTextBuilder.build(assistantStreamingSpeechText("設定は`name`", true)))
        assertEquals("設定は`name", assistantStreamingSpeechText("設定は`name", true))
        verify("設定は``name`literal``です。", "設定はネーム`literalです。")
    }

    @Test fun quotedJapaneseIsoDatesKeepBothDelimitersUntilFormatting() {
        for (offset in listOf(0, 20, 29, 31)) {
            val source = "あ".repeat(offset) + "時刻は`2026-11-16T23:29:15+09:00`です。"
            verify(source, SpeechTextBuilder.build(sanitizeAssistantTextForTts(source, true)))
        }
    }

    @Test fun theSpeechWorkerRejoinsAWordFromColdTransportFragments() {
        val prefix = "私たちの生活に役立つ最新の技術をわかりやすく説明するために"
        val text = prefix + "人工知能を例にします。"
        // Reproduce the two fragments queued while no boundary dictionary was ready.
        val words = JapaneseSpeechStream()
        val spoken = words.append(prefix + "人工知") + words.append("能を例にします。", final = true) + words.finish()
        assertEquals(text, spoken.joinToString(""))
        assertTrue(spoken.any { "人工知能" in it })
        assertFalse(spoken.any { it.endsWith("人工知") || it.startsWith("能") })
    }

    @Test fun partialKanaUnitsAreAlsoJoinedOnTheWorker() {
        val words = JapaneseSpeechStream()
        val spoken = words.append("重さは5キログラ") + words.append("ムです。", final = true) + words.finish()
        assertEquals("重さは5キログラムです。", spoken.joinToString(""))
        assertTrue(spoken.any { "キログラム" in it })
        val quantity = JapaneseSpeechStream()
        val joined = quantity.append("重さは5") + quantity.append("キログラムです。", final = true)
        assertEquals("重さは5キログラムです。", joined.joinToString(""))
        assertTrue(joined.any { "5キログラム" in it })
    }

    @Test fun finalLabelsAndPunctuationAreReleasedWithoutWaitingForAnotherWord() {
        val words = JapaneseSpeechStream()
        assertEquals(listOf("歴史"), words.append("歴史", final = true))
        assertEquals(listOf("こんにちは。"), words.append("こんにちは。"))
        val buffered = words.append("人工知")
        assertTrue(buffered.isEmpty())
        assertEquals(listOf("人工知\n"), words.append("\n"))
        assertTrue(words.finish().isEmpty())
        val uncompleted = JapaneseSpeechStream()
        assertTrue(uncompleted.append("人工知").isEmpty())
        assertEquals(listOf("人工知"), uncompleted.finish())
        assertTrue(uncompleted.finish().isEmpty())
    }

    private fun verify(source: String, expected: String) {
        for (short in listOf(false, true)) for (size in listOf(1, 2, 3, 7, 31, 32, source.length)) {
            var consumed = 0
            var prefix: String? = null
            val spoken = mutableListOf<String>()
            fun update(raw: String, final: Boolean) {
                val text = assistantStreamingSpeechText(raw, final)
                val chunks = requireNotNull(splitQwenRealtimeStreamingText(text, final, consumed, prefix, short)) {
                    "Spoken prefix revised at partition=$size, source=$source"
                }
                for (chunk in chunks.texts) {
                    val clean = sanitizeAssistantStreamingProseForTts(chunk, true)
                    if (clean.isNotBlank()) spoken += SpeechTextBuilder.build(clean)
                }
                consumed = chunks.consumedLength
                prefix = text.trimStart().take(consumed)
            }
            var partial = ""
            for (delta in source.chunked(size)) { partial += delta; update(partial, false) }
            update(source, true)
            assertEquals("partition=$size short=$short source=$source spoken=$spoken", compact(expected), compact(spoken.joinToString("")))
            val count = spoken.size
            update(source, true)
            assertEquals("Repeated completion must not replay speech", count, spoken.size)
        }
    }

    private fun compact(text: String) = text.filterNot(Char::isWhitespace).trimEnd('。')
}
