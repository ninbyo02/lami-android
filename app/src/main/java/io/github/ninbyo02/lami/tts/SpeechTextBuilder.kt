package io.github.ninbyo02.lami.tts

import java.util.Locale

class SpeechTextBuilder private constructor() {
    companion object {
        private const val EMPTY_FALLBACK = "詳しい内容は画面をご確認下さい"

        private val commandLanguages = setOf("bash", "sh", "shell", "zsh")
        private val configLanguages = setOf("json", "yaml", "yml", "toml", "xml")
        private val codeLanguages = setOf(
            "kotlin", "java", "python", "js", "javascript", "ts", "typescript",
            "c", "cpp", "csharp", "go", "rust", "swift", "php"
        )

        private val fencedCodeRegex = Regex("```\\s*([^\\n`]*)\\n?[\\s\\S]*?```")
        private val functionCallRegex = Regex("^[A-Za-z_][\\w.]*\\(\\)$")
        private val inlineCommandRegex = Regex("^[a-zA-Z]{2,}(?:\\s+[\\w./:-]+){1,3}$")
        private val rawUrlRegex = Regex("""(?:https?://|www\.)[^\s\p{Z}。、｡､！？…「」『』【】〈〉《》＜＞（）［］｛｝<>"“”]+""")
        private val markdownDecorationLineRegex = Regex("(?m)^\\s*([#=\\-*`_])\\1{2,}\\s*$")
        private val atxHeadingRegex = Regex("^(\\s{0,3})#{1,6}\\s+(.+?)\\s*$")
        private val terminalHeadingNoteRegex = Regex("^(.+?)（([^（）\\n]+)）(?:。)?$")
        private val repeatedSymbolRegex = Regex("([=\\-*#])\\1{2,}")
        private val multiBlankLineRegex = Regex("\\n{3,}")
        private val unorderedListMarkerRegex = Regex("^(\\s*)[•\\-*]\\s+")
        private val orderedListMarkerRegex = Regex("^(\\s*)\\d+\\.\\s+")
        private val boldAsteriskRegex = Regex("(?<!\\*)\\*\\*([^*\\n]+)\\*\\*(?!\\*)")
        private val boldUnderscoreRegex = Regex("(?<!\\w)__((?=[^\\n]*[^A-Za-z0-9_])[^_\\n]+)__(?!\\w)")
        private val italicAsteriskRegex = Regex("(?<!\\*)\\*([^*\\n]+)\\*(?!\\*)")
        private val italicUnderscoreRegex = Regex("(?<!\\w)_((?=[^\\n]*[^A-Za-z0-9_])[^_\\n]+)_(?!\\w)")
        private val forecastAttributionRegex = Regex(
            """(?:\A|\n(?:\h*\n)*|(?<=[。！？]))\h*出典[:：]\h*([^\n。！？「」『』:：\[\]]+?)\h*の予報を要約(?:[。.]|(?=\h*$))""",
            RegexOption.MULTILINE,
        )
        private val spacedDigitsBeforeJapaneseCounterRegex = Regex(
            "(?<![A-Za-z0-9])\\d(?:[ \\u3000]+\\d)+" +
                "(?=(?:か月|ヶ月|カ月|年|月|日|時間|時|分|秒|人|個|回|円|歳|台|本|枚|件|階|度))"
        )
        private val leadingDecorativeEmojis = listOf(
            "☑️", "✔️", "✅", "☑", "✔",
            "🧠", "💡", "📌", "📍",
            "🔹", "🔸", "⭐", "🌟",
            "🚀", "🎯", "📝", "📖",
            "🤖", "📣", "🎉", "⚠️", "⚠", "❗", "❓", "🔧", "🛠️", "🛠",
            "🧩", "📄", "📘", "📚", "🗂️", "🗂", "🧪", "🎲", "🎮", "🏁", "😊"
        )
        private val trailingDecorativeSmileEmojis = listOf("😊", "😊\uFE0E", "😊\uFE0F")

        fun build(displayText: String): String = build(displayText, replacePlaceNames = false)

        internal fun build(displayText: String, replacePlaceNames: Boolean = false, keepInlineCode: Boolean = false): String {
            if (displayText.isBlank()) {
                return EMPTY_FALLBACK
            }

            val fencedConverted = fencedCodeRegex.replace(displayText) { match ->
                describeCodeLanguage(match.groupValues[1])
            }

            val readJapaneseDates = SpeechIsoDateTime.usesJapaneseReading(displayText)
            val math = readLatexForJapaneseSpeech(fencedConverted)
            val linkLabels = JisX0213SpeechText.normalize(readMarkdownLinkLabelsForSpeech(math), forSynthesis = replacePlaceNames)
            val readings = if (replacePlaceNames) LamiContextualPronunciation.render(LamiPostalPronunciation.renderIfPrepared(linkLabels))
                else linkLabels
            val inlineConverted = SpeechInlineCode.render(readings, final = true, preserveIsoDates = readJapaneseDates,
                keepShortDelimiters = keepInlineCode)

            val urlConverted = rawUrlRegex.replace(inlineConverted) { match ->
                "リンクがあります${trailingUrlPunctuation(match.value)}"
            }
            val unitConverted = SpeechUnits.render(readCelsiusForJapaneseSpeech(urlConverted),
                normalizeDegrees = SpeechUnits.hasJapaneseContext(urlConverted))
            val dateConverted = if (readJapaneseDates) SpeechIsoDateTime.readInJapanese(unitConverted) else unitConverted
            val lineBreakNormalized = readCelsiusForJapaneseSpeech(dateConverted).replace("\r\n", "\n")
            val headingEmojiNormalized = removeLeadingDecorativeEmoji(lineBreakNormalized)
            val atxHeadingStripped = prepareHeadingsForSpeech(headingEmojiNormalized)
            val headingEmojiRenormalized = removeLeadingDecorativeEmoji(atxHeadingStripped)
            val emphasisStripped = stripMarkdownEmphasis(headingEmojiRenormalized)

            val symbolReduced = emphasisStripped
                .replace(markdownDecorationLineRegex, "")
                .replace(repeatedSymbolRegex) { symbolMatch ->
                    symbolMatch.groupValues[1].repeat(2)
                }

            val blankCollapsed = symbolReduced
                .replace(multiBlankLineRegex, "\n\n")
            val listMarkerNormalized = normalizeListMarkers(blankCollapsed)
            val normalized = normalizeCounterNumbers(listMarkerNormalized)
                .trim()
            val trailingSmileNormalized = removeTrailingDecorativeSmile(normalized)
            val attributionSpoken = forecastAttributionRegex.replace(trailingSmileNormalized) { match ->
                val paragraphBreak = if (match.range.first == 0) "" else "\n\n"
                "${paragraphBreak}出典は、${match.groupValues[1].trim()}です。\n\n予報を要約しました。"
            }

            return SpeechJapaneseDateTime.render(attributionSpoken.replace("出典", "しゅってん"))
                .ifEmpty { EMPTY_FALLBACK }
        }

        private fun trailingUrlPunctuation(url: String): String {
            val openers = "([{"
            val closers = ")]}"
            val unmatchedClosers = IntArray(closers.length) { index ->
                url.count { it == closers[index] } - url.count { it == openers[index] }
            }
            var end = url.length
            while (end > 0) {
                val char = url[end - 1]
                val closer = closers.indexOf(char)
                if (char !in ".,;:!?" && (closer < 0 || unmatchedClosers[closer] <= 0)) break
                if (closer >= 0) unmatchedClosers[closer]--
                end--
            }
            return url.substring(end)
        }

        fun normalizeCounterNumbers(text: String): String =
            spacedDigitsBeforeJapaneseCounterRegex.replace(text) { match ->
                match.value.replace(" ", "").replace("\u3000", "")
            }

        internal fun describeCodeLanguage(rawLanguage: String): String {
            val language = rawLanguage
                .trim()
                .lowercase(Locale.ROOT)
                .substringBefore(' ')

            return when {
                language in commandLanguages -> "実行コマンド例があります"
                language in configLanguages -> "設定例があります"
                language in codeLanguages -> "コード例があります"
                language.isBlank() -> "詳細なコード例があります"
                else -> "詳細なコード例があります"
            }
        }

        internal fun convertInlineCode(rawInlineCode: String): String {
            val inlineCode = rawInlineCode.trim()
            if (inlineCode.isEmpty()) {
                return ""
            }
            if (inlineCode.contains('\n')) {
                return "コード"
            }
            if (rawUrlRegex.matches(inlineCode)) {
                return "リンク"
            }
            if (functionCallRegex.matches(inlineCode)) {
                return "関数呼び出し"
            }
            if (inlineCommandRegex.matches(inlineCode)) {
                return "$inlineCode コマンド"
            }
            return if (inlineCode.length <= 20) inlineCode else "コード"
        }

        private fun removeLeadingDecorativeEmoji(text: String): String {
            return text
                .lineSequence()
                .joinToString("\n") { line ->
                    normalizeLeadingDecorativeEmoji(line)
                }
        }

        private fun stripMarkdownEmphasis(text: String): String {
            return text
                .lineSequence()
                .joinToString("\n") { line ->
                    line
                        .replace(boldAsteriskRegex, "$1")
                        .replace(boldUnderscoreRegex, "$1")
                        .replace(italicAsteriskRegex, "$1")
                        .replace(italicUnderscoreRegex, "$1")
                }
        }

        internal fun stripAtxHeadings(text: String): String = mapAtxHeadings(text) { it }

        /** A heading's trailing parenthetical is a spoken aside, not a compound noun. */
        internal fun prepareHeadingsForSpeech(text: String): String = mapAtxHeadings(text) { body ->
            val note = terminalHeadingNoteRegex.matchEntire(body)
            if (note == null) body else {
                val title = note.groupValues[1].trimEnd().trimEnd('、', '：', ':')
                val aside = note.groupValues[2].trim()
                if (title.isBlank() || aside.isBlank()) body else "$title、$aside。"
            }
        }

        private fun mapAtxHeadings(text: String, transform: (String) -> String): String {
            return text
                .lineSequence()
                .joinToString("\n") { line ->
                    val match = atxHeadingRegex.matchEntire(line)
                    if (match != null) {
                        match.groupValues[1] + transform(match.groupValues[2])
                    } else {
                        line
                    }
                }
        }


        private fun normalizeListMarkers(text: String): String {
            return text
                .lineSequence()
                .joinToString("\n") { line ->
                    line
                        .replace(unorderedListMarkerRegex, "$1")
                        .replace(orderedListMarkerRegex, "$1")
                }
        }

        private fun normalizeLeadingDecorativeEmoji(line: String): String {
            val leadingWhitespace = line.takeWhile { it == ' ' || it == '\t' }
            val content = line.removePrefix(leadingWhitespace)

            if (content.isEmpty()) {
                return line
            }

            var normalizedContent = content
            var decorativeEmojiRemoved = false

            while (true) {
                val matchedEmoji = leadingDecorativeEmojis.firstOrNull { emoji ->
                    normalizedContent.startsWith(emoji)
                } ?: break

                decorativeEmojiRemoved = true
                normalizedContent = normalizedContent
                    .removePrefix(matchedEmoji)
                    .dropWhile {
                        it == ' ' ||
                            it == '\t' ||
                            it == '\uFE0E' ||
                            it == '\uFE0F' ||
                            it == '\u200D'
                    }
            }

            if (!decorativeEmojiRemoved) {
                return line
            }

            return leadingWhitespace + normalizedContent
        }

        private fun removeTrailingDecorativeSmile(text: String): String {
            val normalized = text.trimEnd()

            val matchedSuffix = trailingDecorativeSmileEmojis.firstOrNull { emoji ->
                normalized.endsWith(emoji)
            } ?: return text

            val withoutSuffix = normalized.removeSuffix(matchedSuffix).trimEnd()
            if (withoutSuffix.endsWith("😊")) {
                return text
            }

            return withoutSuffix
        }
    }
}
