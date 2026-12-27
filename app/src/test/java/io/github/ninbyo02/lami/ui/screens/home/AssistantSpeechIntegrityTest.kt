package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.LamiSupertonicJapaneseText
import io.github.ninbyo02.lami.tts.readMarkdownLinkLabelsForSpeech
import java.text.Normalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantSpeechIntegrityTest {
    @Test fun decomposedDakutenAndHandakutenKeepTheirPronunciation() {
        val expected = "がくせいです。パンを食べます。"
        val decomposed = Normalizer.normalize(expected, Normalizer.Form.NFD)
        assertEquals(expected, sanitizeAssistantTextForTts(decomposed))
        assertEquals(expected, sanitizeAssistantStreamingTextForTts(decomposed))
        // Not all Japanese combining marks have a precomposed Unicode character.
        assertEquals("か\u309A", sanitizeAssistantTextForTts("か\u309A"))
    }

    @Test fun supplementaryKanjiAndTheirStandaloneLabelsSurviveEveryTextStage() {
        for (text in listOf("𠮷", "𠮷野へ行きます。", "𠮟る")) {
            assertEquals(text, sanitizeAssistantTextForTts(text))
            assertEquals(text, sanitizeAssistantStreamingTextForTts(text))
            assertEquals(text, LamiSupertonicJapaneseText.split(text).joinToString(""))
        }
        assertEquals("𠮷", sanitizeAssistantTextForTts("𠮷\uDB40\uDD00"))
    }

    @Test fun emojiSequencesDisappearWithoutRemovingNeighbouringJapanese() {
        assertEquals("がんばります。", sanitizeAssistantTextForTts("がんばります。👩🏽‍🔬✨⭐️"))
        assertEquals("", sanitizeAssistantTextForTts("👩🏽‍🔬✨⭐️"))
        assertEquals("1項目です。", sanitizeAssistantTextForTts("1️⃣項目です。"))
    }

    @Test fun proseBeforeBetweenAndAfterFencesIsRetainedAcrossEveryTokenPartition() {
        verify("最初の説明です。\n```python\n絶対に読まないコード。\n```\n後ろの説明です。",
            "最初の説明です。後ろの説明です。")
        verify("前の説明。\n~~~json\n読まない設定。\n~~~\n中間の説明。\n```\n読まないコード。\n```\n最後の説明。",
            "前の説明。中間の説明。最後の説明。")
    }

    @Test(timeout = 10_000) fun replaySummarizesLargeHtmlBeforeNormalizingTheSpokenText() {
        val embeddedImage = "A".repeat(600_000)
        val html = "<!doctype html>\n<img src=\"data:image/png;base64,$embeddedImage\">"

        for (fence in listOf("```", "````", "~~~")) {
            val reply = "保存しました。\n\n${fence}html\n$html\n$fence\n\n次に進みます。"
            assertEquals("保存しました。\n\n詳細なコード例があります\n\n次に進みます。", sanitizeAssistantTextForTts(reply, preserveLayout = true))
        }
        assertEquals("詳細なコード例があります", sanitizeAssistantTextForTts(html))
    }

    @Test fun longerFencesDoNotCloseOnAnEmbeddedShorterFence() {
        verify("前の文。\n````markdown\n```\n読まない内容。\n```\n````\n最後の文。", "前の文。最後の文。")
        verify("前の文。\n~~~\n```\n読まない内容。\n~~~\n最後の文。", "前の文。最後の文。")
    }

    @Test fun unfinishedFencesNeverLeakTheirBodyAndDoNotCancelEarlierSpeech() {
        verify("最初の説明は読みます。\n```python\n読まない内容。", "最初の説明は読みます。")
        verify("```python\n読まない内容。\n```\nここから説明します。", "ここから説明します。")
    }

    @Test fun indentedFencesAndWindowsLineEndingsKeepTheFollowingParagraph() {
        verify("最初の説明。\r\n  ```python\r\n読まない内容。\r\n  ```\r\n\r\n次の説明。",
            "最初の説明。次の説明。")
        verify("前の文。\n    ```python\n    読まない内容。\n    ```\n後の文。", "前の文。後の文。")
        verify("前の文。\n\t```python\n\t読まない内容。\n\t```\n後の文。", "前の文。後の文。")
    }

    @Test fun fencesInsideListsAndQuotationsDoNotExposeCodeOrHideTheFollowingProse() {
        verify("前の文。\n- ```python\n    読まない内容。\n    ```\n後の文。", "前の文。後の文。")
        verify("前の文。\n> ```python\n> 読まない内容。\n> ```\n後の文。", "前の文。後の文。")
        verify("前の文。\n> ```python\n> 読まない内容。\n後の文。", "前の文。後の文。")
    }

    @Test fun pendingClosingFenceCannotExposeCodeWhenMoreCharactersArrive() {
        val prefix = "前の文。\n```\n読まない文。\n```"
        assertEquals("前の文。\n", assistantStreamingProse(prefix, final = false))
        assertEquals("前の文。\n", assistantStreamingProse(prefix + "not-a-closer\nまだコード。", final = false))
        verify(prefix + "not-a-closer\nまだコード。\n```\n後の文。", "前の文。後の文。")
    }

    @Test fun shortLiteralBackticksAndLinksAreNotMistakenForFencedCode() {
        assertEquals("前の文。\n`", assistantStreamingProse("前の文。\n`", final = true))
        assertEquals("前の文。\n", assistantStreamingProse("前の文。\n`", final = false))
        verify("[前の説明](https://example.test)です。\n```\n読まない。\n```\n[後の説明](https://example.test)です。",
            "前の説明です。後の説明です。")
        assertEquals("文章内の```はそのままです。", assistantStreamingProse("文章内の```はそのままです。", final = true))
    }

    @Test fun leadingProseIsAvailableBeforeTheCodeBlockOrResponseFinishes() {
        val source = "今から手順を説明します。\n```python\nまだコードを生成中"
        val projected = assistantStreamingProse(source, final = false)
        assertTrue(projected.startsWith("今から手順を説明します。"))
        val ready = splitQwenRealtimeStreamingText(projected, false, 0, null, shortPhrases = true)
        assertNotNull(ready)
        assertTrue(ready!!.texts.isNotEmpty())
        assertFalse(ready.texts.joinToString("").contains("生成中"))
    }

    @Test fun combiningMarksAreRetainedAcrossStreamingChunkBoundaries() {
        val expected = "がくせいです。" + "パンを食べます。".repeat(8) + "𠮷野へ行きます。"
        verify(Normalizer.normalize(expected, Normalizer.Form.NFD), expected)
    }

    @Test fun calculusReadingsAreStableWhenAMissingDisplayCloserIsRecovered() {
        val source = """
            計算します。

            $$
            3x^2-2

            $$\large \int_0^2 x^2\,dx=\frac{8}{3}$$

            以上です。
        """.trimIndent()
        val replay = sanitizeAssistantTextForTts(source, preserveLayout = true)
        assertTrue(replay, replay.contains("エックスの2乗"))
        assertTrue(replay, replay.contains("0から2まで、"))
        assertTrue(replay, replay.contains("3分の8"))
        assertFalse(replay, replay.contains("$$") || replay.contains("\\large"))
        verify(source, replay)
    }

    @Test fun rhoSoundsTheSameInReplayAndAcrossStreamingChunks() {
        val source = "抵抗率を使います。\n\n$$\n" + """R=\rho\frac{ℓ}{A}""" + "\n$$\n\n以上です。"
        val expected = "抵抗率を使います。\n\nアール イコール ロー かける エー分のエル。\n\n以上です。"
        assertEquals(expected, sanitizeAssistantTextForTts(source, preserveLayout = true))
        verify(source, expected)
    }

    @Test fun reasonAndProportionReadingsStayStableAcrossStreamingChunks() {
        val context = "抵抗率と断面積が一定であれば、導線の長さと抵抗の関係は次のとおりです。"
        val expected = "$context\nなぜならば、式を整理できるからです。\nしたがって、アールはエルに比例する。"
        for (relation in listOf("R ∝ ℓ", "`R ∝ ℓ`", """\(R \propto \ell\)""")) {
            val source = "$context\n∵ 式を整理できるからです。\n∴ $relation。"
            assertEquals(expected, sanitizeAssistantTextForTts(source, preserveLayout = true))
            verify(source, expected)
        }
        val prefix = "導線の抵抗を計算すると、" + "長さとの関係について考えてみます".repeat(3) + "ので、"
        verify("${prefix}R ∝ ℓ。", "${prefix}アールはエルに比例する。")
    }

    @Test fun liveEarlySpeechWaitsForBothProportionalOperands() {
        val chunks = LiveConversationSpeechChunks(realtimeQwenPhrases = true, streamConfirmedSentences = true)
        // The opening plus R exceeds the early chunk budget by one character.
        val opening = "あ".repeat(32)
        val spoken = mutableListOf<String>()
        chunks.onPartial(opening + "R", spoken::add)
        chunks.onPartial(opening + "R ∝ ℓ", spoken::add)
        assertTrue(spoken.isEmpty())
        chunks.finish(opening + "R ∝ ℓ。", spoken::add)
        assertEquals(listOf(opening + "アールはエルに比例する。"), spoken)
    }

    @Test fun pendingListMarkerDoesNotExposeThenRetractANumericAnswer() {
        val prefix = "積分結果は2\n"
        assertEquals(prefix, assistantStreamingProse(prefix + "*", final = false))
        assertEquals(prefix, assistantStreamingProse(prefix + "* ", final = false))
    }

    @Test fun orderedListMarkersAreOmittedBeforeReplayAndStreamingSplitTheText() {
        val expected = "手順を説明します。\n\n5分待ちます。\n3.14を使います。\n第1項を確認します。"
        for (delimiter in listOf('.', ')')) {
            val source = "手順を説明します。\n\n1$delimiter 5分待ちます。\n2$delimiter 3.14を使います。\n第1項を確認します。"
            assertEquals(expected, sanitizeAssistantTextForTts(source, preserveLayout = true))
            assertEquals(compact(expected), compact(sanitizeAssistantTextForTts(source)))
            verify(source, expected)
        }
    }

    private fun verify(source: String, expected: String) {
        for (short in listOf(false, true)) for (size in listOf(1, 2, 3, 7, 31, 32, source.length)) {
            var consumed = 0
            var prefix: String? = null
            val spoken = mutableListOf<String>()
            fun update(raw: String, final: Boolean) {
                val text = assistantStreamingSpeechText(raw, final)
                val chunks = requireNotNull(splitQwenRealtimeStreamingText(text, final, consumed, prefix, shortPhrases = short)) {
                    "A fence revised spoken prose: size=$size; short=$short; raw=$raw"
                }
                spoken += chunks.texts.map { sanitizeAssistantStreamingProseForTts(it, preserveLayout = true) }
                consumed = chunks.consumedLength
                prefix = text.trimStart().take(consumed)
            }
            var partial = ""
            for (delta in source.chunked(size)) { partial += delta; update(partial, false) }
            update(source, true)
            assertEquals("partition=$size; short=$short; spoken=$spoken", compact(expected), compact(spoken.joinToString("")))
            val count = spoken.size
            update(source, true)
            assertEquals("The final callback must not repeat speech", count, spoken.size)
        }
    }

    private fun compact(text: String) = text.filterNot(Char::isWhitespace)
}
