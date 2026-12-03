package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantStreamingTextForTts
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTextBuilderTest {
    @Test
    fun japaneseIsoDatesAndTimes_useSpokenUnits() {
        val input = "現在の時刻は `2026-11-16T23:29:15+09:00` です。明日の日付は 2026-11-17 です。"

        assertEquals(
            "現在の時刻は ニセンニジュウロクネンじゅういちがつじゅうろくにち にじゅうさんじにじゅうきゅうふんじゅうごびょう（協定世界時より9時間進んだ時刻） です。明日の日付は ニセンニジュウロクネンじゅういちがつじゅうしちにち です。",
            SpeechTextBuilder.build(input),
        )
    }

    @Test
    fun isoTimeWithInvalidSeconds_isReportedWithoutGuessing() {
        assertEquals("現在の時刻は 無効な日時 です。", SpeechTextBuilder.build("現在の時刻は 2026-11-16T23:00:77 です。"))
    }

    @Test
    fun isoOffsetMinutesAndDateOnlyOutput_areReadInJapanese() {
        assertEquals(
            "ニセンニジュウロクネンじゅういちがつじゅうろくにち よじごふんろくびょう（協定世界時より3時間さんじゅっぷん遅れた時刻）",
            SpeechTextBuilder.build("2026-11-16T04:05:06-03:30"),
        )
        assertEquals("ニセンニジュウロクネンじゅういちがつじゅうろくにち よじごふんろくびょう（協定世界時）", SpeechTextBuilder.build("2026-11-16T04:05:06Z"))
        assertEquals("ニセンニジュウロクネンじゅういちがつじゅうしちにち", SpeechTextBuilder.build("2026-11-17"))
        assertEquals("ニセンニジュウロクネンじゅういちがつじゅうしちにち。", SpeechTextBuilder.build("2026-11-17。"))
    }

    @Test
    fun englishDatesAndDatesEmbeddedInIdentifiers_arePreserved() {
        val english = "Tomorrow is 2026-11-17."
        val identifier = "この値は build2026-11-17 です。"
        assertEquals(english, SpeechTextBuilder.build(english))
        assertEquals(identifier, SpeechTextBuilder.build(identifier))
    }

    @Test
    fun japaneseCelsiusTemperatures_areReadInDegrees() {
        assertEquals("18度", SpeechTextBuilder.build("18 ℃"))
        assertEquals("マイナス2度", SpeechTextBuilder.build("-2°C"))
        assertEquals(
            "最低気温はマイナス2.5度です。",
            SpeechTextBuilder.build("最低気温は－２．５ °Ｃです。"),
        )
    }

    @Test
    fun englishTemperaturesAndIdentifierUnitsArePreservedWhileAnglesAreRead() {
        val english = "Tomorrow's temperature is 18°C."
        val otherDegrees = "角度は90°、機種はA18℃Xです。"
        assertEquals(english, SpeechTextBuilder.build(english))
        assertEquals("角度は90度、機種はA18℃Xです。", SpeechTextBuilder.build(otherDegrees))
    }

    @Test
    fun markdownLinks_useTheirVisibleLabels() {
        assertEquals(
            "詳細は 公式ガイド と よくある質問 をご覧ください。",
            SpeechTextBuilder.build(
                "詳細は [**公式ガイド**](<https://example.test/manual> \"説明\") と " +
                    "[よくある質問](https://example.test/help_(Japan)) をご覧ください。",
            ),
        )
    }

    @Test
    fun forecastAttribution_isReadAsASeparateParagraphAfterThePrecedingForecast() {
        val forecast = "明日は晴れる見込みです。\n\n" +
            "出典: [気象庁](https://www.jma.go.jp/bosai/forecast/#area_type=offices&area_code=130000) の予報を要約"
        val expected = "明日は晴れる見込みです。\n\nしゅってんは、気象庁です。\n\n予報を要約しました。"

        assertEquals(expected, SpeechTextBuilder.build(forecast))
        assertEquals(expected, SpeechTextBuilder.build(forecast.replace("\n\n", "\n")))
        assertEquals(expected, SpeechTextBuilder.build(forecast.replace("\n\n", "\n \n")))
        val sanitized = sanitizeAssistantTextForTts(forecast)
        assertEquals("明日は晴れる見込みです。出典: 気象庁 の予報を要約", sanitized)
        assertEquals(expected, SpeechTextBuilder.build(sanitized))
    }

    @Test
    fun forecastAttribution_keepsTheSourceTitleAndLeavesOtherCitationsAlone() {
        assertEquals(
            "しゅってんは、Open-Meteoです。\n\n予報を要約しました。詳細は画面をご覧ください。",
            SpeechTextBuilder.build("出典： [Open-Meteo](https://open-meteo.com)の予報を要約。詳細は画面をご覧ください。"),
        )
        assertEquals(
            "しゅってん: 気象庁 の資料を参照。例では「しゅってん: 気象庁 の予報を要約」と書きます。",
            SpeechTextBuilder.build("出典: [気象庁](https://example.test) の資料を参照。例では「出典: 気象庁 の予報を要約」と書きます。"),
        )
    }

    @Test
    fun linkNormalization_staysOutsideCodeImagesAndEscapedMarkdown() {
        val inline = "`[コード例](https://example.test)`"
        val fence = "```markdown\n[コード例](https://example.test)\n```"
        val escaped = "\\[エスケープ](https://example.test)"
        val image = "![画像](https://example.test/image.png)"
        val example = "$inline\n$fence\n$escaped\n$image\n[出典](https://example.test)"

        assertEquals("$inline\n$fence\n$escaped\n$image\n出典", readMarkdownLinkLabelsForSpeech(example))
    }

    @Test
    fun cumulativeSpeech_waitsForCompleteLinkSyntaxThenAppendsItsLabel() {
        val prefix = "前の文。出典: "
        val link = "[気象庁](https://example.test/forecast_(Tokyo))"
        for (end in 1 until link.length) {
            assertEquals(prefix, readMarkdownLinkLabelsForSpeech(prefix + link.take(end), holdPendingLink = true))
        }
        assertEquals("${prefix}気象庁", readMarkdownLinkLabelsForSpeech(prefix + link, holdPendingLink = true))
        assertEquals("${prefix}[注]は注釈", readMarkdownLinkLabelsForSpeech("${prefix}[注]は注釈", holdPendingLink = true))
        assertEquals("${prefix}[注]", readMarkdownLinkLabelsForSpeech("${prefix}[注]"))
    }

    @Test
    fun streamingSpeech_keepsAReadableSourceLineWithoutSpeakingCode() {
        val text = "```markdown\n[コード例](https://example.test)\n```\n変数[x]を操作します。\n" +
            "出典: [気象庁](https://www.jma.go.jp/bosai/forecast/) の予報を要約"

        val speech = sanitizeAssistantStreamingTextForTts(text)
        assertEquals("変数[x]を操作します。出典: 気象庁 の予報を要約", speech)
        assertEquals("変数[x]を操作します。\n\nしゅってんは、気象庁です。\n\n予報を要約しました。", SpeechTextBuilder.build(speech))
    }

    @Test
    fun sourceReading_doesNotChangePrecipitationOrOtherWords() {
        assertEquals(
            "降水確率は70%です。しゅってんは気象庁です。出展は来週です。",
            SpeechTextBuilder.build("降水確率は70%です。出典は気象庁です。出展は来週です。"),
        )
    }

    @Test
    fun kotlinCodeBlock_isConvertedToCodeGuide() {
        val input = """
            説明です。
            ```kotlin
            val message = \"hello\"
            ```
        """.trimIndent()

        val actual = SpeechTextBuilder.build(input)

        assertTrue(actual.contains("コード例があります"))
        assertFalse(actual.contains("val message"))
    }

    @Test
    fun bashCodeBlock_isConvertedToCommandGuide() {
        val input = """
            ```bash
            ./gradlew test
            ```
        """.trimIndent()

        val actual = SpeechTextBuilder.build(input)

        assertEquals("実行コマンド例があります", actual)
    }

    @Test
    fun jsonCodeBlock_isConvertedToConfigGuide() {
        val input = """
            ```json
            {\"name\":\"lami\"}
            ```
        """.trimIndent()

        val actual = SpeechTextBuilder.build(input)

        assertEquals("設定例があります", actual)
    }

    @Test
    fun unknownCodeBlock_isConvertedToDetailedCodeGuide() {
        val input = """
            ```
            custom value
            ```
        """.trimIndent()

        val actual = SpeechTextBuilder.build(input)

        assertEquals("詳細なコード例があります", actual)
    }

    @Test
    fun rawUrl_isConvertedToLinkGuide() {
        val input = "詳細は https://example.com/docs を参照してください"

        val actual = SpeechTextBuilder.build(input)

        assertEquals("詳細は リンクがあります を参照してください", actual)
    }

    @Test
    fun rawUrl_preservesAdjacentJapaneseSentencesAndQuotes() {
        assertEquals(
            "リンクがあります。続けて確認してください。",
            SpeechTextBuilder.build("https://example.com。続けて確認してください。"),
        )
        assertEquals(
            "「リンクがあります」、次をご覧ください。",
            SpeechTextBuilder.build("「www.example.com?lang=ja#guide」、次をご覧ください。"),
        )
    }

    @Test
    fun rawUrl_keepsWrappingPunctuationButOmitsBalancedUrlParentheses() {
        assertEquals(
            "See (リンクがあります). Then continue.",
            SpeechTextBuilder.build("See (https://example.com/Forecast_(Tokyo)). Then continue."),
        )
        assertEquals(
            "リンクがあります! 続けてください。",
            SpeechTextBuilder.build("https://example.com! 続けてください。"),
        )
    }

    @Test
    fun emptyText_returnsFallbackMessage() {
        val actual = SpeechTextBuilder.build("   ")

        assertEquals("詳しい内容は画面をご確認下さい", actual)
    }

    @Test
    fun codeBlockOnly_returnsGuideOnly() {
        val input = """
            ```python
            print('hello')
            ```
        """.trimIndent()

        val actual = SpeechTextBuilder.build(input)

        assertEquals("コード例があります", actual)
    }

    @Test
    fun inlineCode_handlesRepresentativeCases() {
        val input = "`https://example.com` と `runTask()` と `git status` を確認"

        val actual = SpeechTextBuilder.build(input)

        assertEquals("リンク と 関数呼び出し と git status コマンド を確認", actual)
    }

    @Test
    fun inlineCode_classificationBoundariesStayStableAcrossRepeatedCalls() {
        val cases = listOf(
            " _task.run() " to "関数呼び出し",
            "runTask(1)" to "runTask(1)",
            "1task()" to "1task()",
            "git status" to "git status コマンド",
            "git\tstatus" to "git\tstatus コマンド",
            "sh a b c" to "sh a b c コマンド",
            "sh a b c d" to "sh a b c d",
            "x status" to "x status",
            "git --version" to "git --version コマンド",
            "git status!" to "git status!",
            "abcdefghijklmnopqrst" to "abcdefghijklmnopqrst",
            "abcdefghijklmnopqrstu" to "コード",
            "git\nstatus" to "コード",
            "https://example.com" to "リンク",
            "   " to "詳しい内容は画面をご確認下さい"
        )

        repeat(3) {
            for ((code, expected) in cases) {
                assertEquals(code, expected, SpeechTextBuilder.build("`$code`"))
            }
        }
        val repeated = "`runTask()` と `git status` と `runTask()` と `git status`"
        assertEquals(
            "関数呼び出し と git status コマンド と 関数呼び出し と git status コマンド",
            SpeechTextBuilder.build(repeated)
        )
    }

    @Test
    fun repeatedSymbols_areReduced() {
        val input = "見出し==== と 区切り---- と 強調****"

        val actual = SpeechTextBuilder.build(input)

        assertEquals("見出し== と 区切り-- と 強調**", actual)
    }

    @Test
    fun consecutiveBlankLines_areCollapsed() {
        val input = "1行目\n\n\n\n2行目"

        val actual = SpeechTextBuilder.build(input)

        assertEquals("1行目\n\n2行目", actual)
    }

    @Test
    fun spacedDigitsBeforeJapaneseCounter_areJoinedForNaturalSpeech() {
        val actual = SpeechTextBuilder.build("一年は1 2ヶ月です。参加者は1 5人です。")

        assertEquals("一年は12ヶ月です。参加者は15人です。", actual)
    }

    @Test
    fun spacedDigitsWithoutJapaneseCounter_arePreserved() {
        val actual = SpeechTextBuilder.build("暗証番号は1 2 3 4です。")

        assertEquals("暗証番号は1 2 3 4です。", actual)
    }

    @Test
    fun headingEmoji_isRemovedAtLineStart() {
        val input = "✅ 機能:\n🧠 動作方法:"

        val actual = SpeechTextBuilder.build(input)

        assertEquals("機能:\n動作方法:", actual)
    }

    @Test
    fun headingCheckEmojiWithVariationSelector_isRemoved() {
        val actual = SpeechTextBuilder.build("✅ 機能説明:")

        assertEquals("機能説明:", actual)
    }

    @Test
    fun headingCheckEmoji_isRemoved() {
        val actual = SpeechTextBuilder.build("✅ 機能:")

        assertEquals("機能:", actual)
    }

    @Test
    fun headingPageEmoji_isRemoved() {
        val actual = SpeechTextBuilder.build("📄 HTMLコード:")

        assertEquals("HTMLコード:", actual)
    }

    @Test
    fun headingPinEmoji_isRemoved() {
        val actual = SpeechTextBuilder.build("📌 注意点:")

        assertEquals("注意点:", actual)
    }

    @Test
    fun headingBrainEmoji_isRemoved() {
        val actual = SpeechTextBuilder.build("🧠 今後追加できる機能:")

        assertEquals("今後追加できる機能:", actual)
    }

    @Test
    fun headingDiceEmoji_isRemoved() {
        val actual = SpeechTextBuilder.build("🎲 HTML + JavaScriptで作成した双六ゲーム")

        assertEquals("HTML + JavaScriptで作成した双六ゲーム", actual)
    }

    @Test
    fun headingGamepadEmoji_isRemoved() {
        val actual = SpeechTextBuilder.build("🎮 操作方法:")

        assertEquals("操作方法:", actual)
    }

    @Test
    fun headingGamepadEmojiWithVariationSelector_isRemoved() {
        val actual = SpeechTextBuilder.build("🎮️ 操作方法:")

        assertEquals("操作方法:", actual)
    }

    @Test
    fun headingFlagEmoji_isRemoved() {
        val actual = SpeechTextBuilder.build("🏁 レースゲームのコード")

        assertEquals("レースゲームのコード", actual)
    }

    @Test
    fun headingFlagEmojiWithVariationSelector_isRemoved() {
        val actual = SpeechTextBuilder.build("🏁️ レースゲームのコード")

        assertEquals("レースゲームのコード", actual)
    }

    @Test
    fun headingSmileEmoji_isRemoved() {
        val actual = SpeechTextBuilder.build("😊 ありがとうございます")

        assertEquals("ありがとうございます", actual)
    }

    @Test
    fun headingSmileEmojiWithVariationSelector_isRemoved() {
        val actual = SpeechTextBuilder.build("😊️ ありがとうございます")

        assertEquals("ありがとうございます", actual)
    }

    @Test
    fun headingPuzzleEmoji_isRemoved() {
        val actual = SpeechTextBuilder.build("🧩 拡張例:")

        assertEquals("拡張例:", actual)
    }

    @Test
    fun boldMarkdown_isStrippedButContentRemains() {
        val actual = SpeechTextBuilder.build("**Minimaxアルゴリズム**")

        assertEquals("Minimaxアルゴリズム", actual)
    }

    @Test
    fun underscoreBoldMarkdown_isStrippedButContentRemains() {
        val actual = SpeechTextBuilder.build("__Alpha-Beta剪定__")

        assertEquals("Alpha-Beta剪定", actual)
    }

    @Test
    fun italicMarkdown_isStrippedButContentRemains() {
        val actual = SpeechTextBuilder.build("*強調*")

        assertEquals("強調", actual)
    }

    @Test
    fun asteriskList_isNormalizedForSpeech() {
        val input = "* 項目A\n* 項目B"

        val actual = SpeechTextBuilder.build(input)

        assertEquals("項目A\n項目B", actual)
    }

    @Test
    fun trailingEmoji_isPreserved() {
        val actual = SpeechTextBuilder.build("成功しました ✅")

        assertEquals("成功しました ✅", actual)
    }

    @Test
    fun trailingSmileEmoji_isRemoved() {
        val actual = SpeechTextBuilder.build("追加できますよ 😊")

        assertEquals("追加できますよ", actual)
    }

    @Test
    fun trailingSmileEmojiWithVariationSelector_isRemoved() {
        val actual = SpeechTextBuilder.build("追加できますよ 😊️")

        assertEquals("追加できますよ", actual)
    }

    @Test
    fun trailingSmileEmojiAfterPeriod_isRemoved() {
        val actual = SpeechTextBuilder.build("追加できますよ。😊")

        assertEquals("追加できますよ。", actual)
    }

    @Test
    fun atxHeading_level1_isStripped() {
        val actual = SpeechTextBuilder.build("# 概要")

        assertEquals("概要", actual)
    }

    @Test
    fun atxHeading_level2_isStripped() {
        val actual = SpeechTextBuilder.build("## チェック")

        assertEquals("チェック", actual)
    }

    @Test
    fun atxHeading_level3_isStripped() {
        val actual = SpeechTextBuilder.build("### 注意事項")

        assertEquals("注意事項", actual)
    }

    @Test
    fun atxHeadingWithPinEmoji_isFullyNormalized() {
        val actual = SpeechTextBuilder.build("## 📌 使い方")

        assertEquals("使い方", actual)
    }

    @Test
    fun atxHeadingWithBrainEmoji_isFullyNormalized() {
        val actual = SpeechTextBuilder.build("## 🧠 次の改善案（任意）")

        assertEquals("次の改善案、任意。", actual)
    }

    @Test
    fun atxHeadingWithCheckEmoji_isFullyNormalized() {
        val actual = SpeechTextBuilder.build("### ✅ 機能説明")

        assertEquals("機能説明", actual)
    }

    @Test
    fun plainHeadingEmojiStillRemoved() {
        val actual = SpeechTextBuilder.build("📌 注意点:")

        assertEquals("注意点:", actual)
    }

    @Test
    fun atxHeadingWithoutEmoji_isStillStripped() {
        val actual = SpeechTextBuilder.build("## 注意事項")

        assertEquals("注意事項", actual)
    }

    @Test
    fun atxHeading_afterEmojiRemoval_isStripped() {
        val actual = SpeechTextBuilder.build("🤖 ## AIの改善案")

        assertEquals("AIの改善案", actual)
    }

    @Test
    fun inlineHash_isPreserved() {
        val actual = SpeechTextBuilder.build("C# は別物です")

        assertEquals("C# は別物です", actual)
    }

    @Test
    fun hashtag_isPreserved() {
        val actual = SpeechTextBuilder.build("今日は #hashtag を使う")

        assertEquals("今日は #hashtag を使う", actual)
    }

    @Test
    fun nonHeadingDoubleHashWithoutSpace_isPreserved_orHandledSafely() {
        val actual = SpeechTextBuilder.build("##チェック")

        assertEquals("##チェック", actual)
    }

    @Test
    fun mixedHeadingAndBold_areNormalized() {
        val actual = SpeechTextBuilder.build("🤖 **AIの改善案**")

        assertEquals("AIの改善案", actual)
    }

    @Test
    fun bulletList_isNormalizedForSpeech() {
        val input = "• 項目A\n• 項目B\n• 項目C"

        val actual = SpeechTextBuilder.build(input)

        assertEquals("項目A\n項目B\n項目C", actual)
    }

    @Test
    fun dashList_isNormalizedForSpeech() {
        val input = "- 手順A\n- 手順B"

        val actual = SpeechTextBuilder.build(input)

        assertEquals("手順A\n手順B", actual)
    }

    @Test
    fun numberedList_isNormalizedForSpeech() {
        val input = "1. 手順A\n2. 手順B\n3. 手順C"

        val actual = SpeechTextBuilder.build(input)

        assertEquals("手順A\n手順B\n手順C", actual)
    }

    @Test
    fun mixedListMarkers_areNormalizedForSpeech() {
        val input = """
            • 項目A
            - 項目B
            * 項目C

            1. 手順A
            2. 手順B
        """.trimIndent()

        val actual = SpeechTextBuilder.build(input)

        assertEquals("項目A\n項目B\n項目C\n\n手順A\n手順B", actual)
    }

    @Test
    fun inlineNumericText_isPreserved() {
        val actual = SpeechTextBuilder.build("version 1.2 を確認")

        assertEquals("version 1.2 を確認", actual)
    }

    @Test
    fun inlineHashText_isPreserved() {
        val actual = SpeechTextBuilder.build("C# は別物です")

        assertEquals("C# は別物です", actual)
    }

    @Test
    fun htmlCodeBlock_isReplacedWithGuideOnly() {
        val input = """
            以下はサンプルです。

            ```html
            <!DOCTYPE html>
            <html lang="ja">
            <body>
              <h1>タイトル</h1>
            </body>
            </html>
            ```

            実行してください。
        """.trimIndent()

        val actual = SpeechTextBuilder.build(input)

        assertContainsAll(actual, "以下はサンプルです。", "実行してください。")
        assertContainsCodeGuide(actual)
        assertContainsNone(actual, "<html", "<body", "<h1>", "<!DOCTYPE html>")
    }

    @Test
    fun codeBlockEmoji_isNotIncludedInSpeechText() {
        val input = """
            ゲーム例です。

            ```html
            <h1>🎯 ホッケーゲーム 🎯</h1>
            const symbols = ['🍎', '🍌', '🍇'];
            ```

            以上です。
        """.trimIndent()

        val actual = SpeechTextBuilder.build(input)

        assertContainsAll(actual, "ゲーム例です。", "以上です。")
        assertContainsCodeGuide(actual)
        assertContainsNone(actual, "🎯", "🍎", "🍌", "🍇")
    }

    @Test
    fun codeBlockSymbolsAndComments_areNotIncludedInSpeechText() {
        val input = """
            説明です。

            ```js
            // ゲームの初期化
            const score = 0;
            ====
            ****
            ```
        """.trimIndent()

        val actual = SpeechTextBuilder.build(input)

        assertTrue(actual.contains("説明です。"))
        assertContainsCodeGuide(actual)
        assertFalse(actual.contains("//"))
        assertFalse(actual.contains("const score"))
        assertFalse(actual.contains("===="))
        assertFalse(actual.contains("****"))
    }

    @Test
    fun surroundingText_isPreservedWhenCodeBlockExists() {
        val input = """
            これは双六ゲームの例です。

            ```html
            <div>🎲 game</div>
            ```

            ブラウザで実行してください。
        """.trimIndent()

        val actual = SpeechTextBuilder.build(input)

        assertContainsAll(actual, "これは双六ゲームの例です。", "ブラウザで実行してください。")
        assertContainsCodeGuide(actual)
        assertContainsNone(actual, "🎲", "<div>")
    }


    @Test
    fun pythonFencedCode_isReplacedWithCodeGuideWithoutReadingBody() {
        val input = """
            Pythonの例です。

            ```python
            def hello(name: str) -> None:
                print(f"Hello, {name}")
            ```

            `print()` を実行します。
        """.trimIndent()

        val actual = SpeechTextBuilder.build(input)

        assertContainsAll(actual, "Pythonの例です。", "関数呼び出し を実行します。")
        assertTrue(actual.contains("コード例があります"))
        assertContainsNone(actual, "def hello", "Hello, {name}")
    }

    @Test
    fun ttsSanitizeEquivalent_preservesFencedCodeStructure() {
        val input = "```python\r\nimport pygame\r\ndef hello():\r\n    pass\r\n```"

        val sanitized = sanitizeTextForTtsEquivalent(input)

        assertTrue(sanitized.contains("```python\n"))
        assertTrue(sanitized.contains("\ndef hello():\n"))
        assertTrue(sanitized.contains("\n```"))
    }

    @Test
    fun speechTextBuilder_withSanitizedMarkdown_replacesPythonCodeBlock() {
        val markdown = """
            手順です。

            ```python
            import pygame
            def hello():
                print("hi")
            ```

            箇条書き:
            - 実行する
        """.trimIndent()

        val actual = SpeechTextBuilder.build(sanitizeTextForTtsEquivalent(markdown))

        assertTrue(actual.contains("コード例があります"))
        assertContainsAll(actual, "手順です。", "箇条書き:", "実行する")
        assertContainsNone(actual, "def hello", "import pygame")
    }

    private fun sanitizeTextForTtsEquivalent(text: String): String = text
        .replace("\r\n", "\n")
        .replace("\r", "\n")
        .replace("☺", "")
        .replace("☻", "")
        .replace("*", "")
        .lineSequence()
        .joinToString("\n") { line ->
            line.replace(Regex("[ \\t]+"), " ").trimEnd()
        }
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    private fun assertContainsCodeGuide(actual: String) {
        assertTrue(
            actual.contains("コード例があります") ||
                actual.contains("詳細なコード例があります")
        )
    }

    private fun assertContainsAll(actual: String, vararg expectedFragments: String) {
        expectedFragments.forEach { fragment ->
            assertTrue(actual.contains(fragment))
        }
    }

    private fun assertContainsNone(actual: String, vararg unexpectedFragments: String) {
        unexpectedFragments.forEach { fragment ->
            assertFalse(actual.contains(fragment))
        }
    }
}
