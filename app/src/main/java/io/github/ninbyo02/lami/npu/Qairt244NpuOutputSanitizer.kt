package io.github.ninbyo02.lami.npu

import io.github.ninbyo02.lami.math.isStandaloneLatexDisplayDelimiter
import io.github.ninbyo02.lami.ui.text.fencedMarkdownCodeRanges
import io.github.ninbyo02.lami.ui.text.mapMarkdownProse

internal object Qairt244NpuOutputSanitizer {
    private val templateToken = listOf(
        """<start_of_turn>(?:[ \t]*(?:user|model)(?:>|(?=[ \t]|$)))?""",
        """</[ \t]*start_of_turn[ \t]*(?:>|(?=$))""",
        """</?[ \t]*end_of_turn[ \t]*(?:>|(?=$))""",
        """<\|turn>(?:[ \t]*(?:system|user|model))?""",
        """<turn\|>""",
        """<\|channel>(?:[ \t]*(?:analysis|final))?""",
        """<channel\|>""",
        """<end(?=[ \t]*$)""",
    ).joinToString("|", "(?:", ")")
    private val templateTokens = Regex("(?im)$templateToken")
    private val edgeTemplateTokens = Regex(
        "(?im)^(?:[ \t]*$templateToken)+[ \t]*(?:\r\n|\r|\n|$)|" +
            "^(?:[ \t]*$templateToken)+|(?:$templateToken[ \t]*)+$",
    )
    private val escapedNewline = Regex("""\\+r\\+n|\\+n""")
    private val escapedStandaloneQuote = Regex("""\A>(?=\\+(?:r\\+)?n)""")
    private val sourceLinePattern = Regex("""(?m)^[^\r\n]*""")
    private val nextQuoteLine = Regex("""(?:\r\n?|\n)[ \t]*>""")
    private val markdownBlockMarker = Regex("""^(?:#{1,6}(?:[ \t]|$)|[-*+][ \t]+|\d{1,9}[.)][ \t]+|[-*_]{3,}[ \t]*$)""")
    private val roleLinePattern = Regex("^(?:user|model|assistant|ユーザー|アシスタント)\\s*:?\\s*$", RegexOption.IGNORE_CASE)
    private val userPrefixPattern = Regex("^(?:user|ユーザー)\\s*:\\s*", RegexOption.IGNORE_CASE)
    private val assistantPrefixPattern = Regex("^(?:assistant|model|アシスタント)\\s*:\\s*", RegexOption.IGNORE_CASE)
    private val promptInstructionEchoPrefixes = listOf(
        "必ず日本語だけで",
        "日本語で最終回答だけ",
        "ユーザーの文を繰り返さず",
        "あなたは日本語だけで短く答える",
    )

    data class Result(
        val rawOutput: String,
        val sanitizedOutput: String,
        val sanitizerApplied: Boolean,
        val removedTemplateTokenCount: Int,
        val removedPromptEcho: Boolean,
        val codeBlockDetected: Boolean,
        val codeFenceCompleted: Boolean,
    )

    fun decodeEscapedNewlines(value: String): String {
        if ("\\n" !in value) return value
        return mapMarkdownProse(escapedStandaloneQuote.replace(value, "")) { prose ->
            escapedNewline.replace(prose, "\n")
        }
    }

    fun stripTemplateTokens(value: String, onRemoved: (Int) -> Unit = {}): String =
        mapMarkdownProse(value) { prose -> stripProseTemplateTokens(prose, onRemoved) }

    private fun stripProseTemplateTokens(value: String, onRemoved: (Int) -> Unit): String =
        edgeTemplateTokens.replace(value) { match ->
            onRemoved(templateTokens.findAll(match.value).count())
            ""
        }

    fun sanitize(rawOutput: String, prompt: String): Result {
        val normalizedRaw = decodeEscapedNewlines(rawOutput)
        var removedTemplateTokenCount = 0
        fun countTemplateTokens(removed: Int) {
            removedTemplateTokenCount += removed
        }
        val withoutTemplateTokens = stripTemplateTokens(normalizedRaw, ::countTemplateTokens)

        val promptEcho = prompt.trim()
        var removedPromptEcho = false
        val keptLines = mutableListOf<String>()
        var naturalTextStarted = false
        var removedLeadingDrift = false
        var previousPlainLine: String? = null
        var markdownDetected = false
        var codeBlockDetected = false
        var codeFenceCompleted = false
        val fences = fencedMarkdownCodeRanges(withoutTemplateTokens).iterator()
        var fence = if (fences.hasNext()) fences.next() else null
        for (source in sourceLinePattern.findAll(withoutTemplateTokens)) {
            val lineStart = source.range.first
            if (fence != null && lineStart >= fence.endExclusive) {
                fence = if (fences.hasNext()) fences.next() else null
            }
            if (fence != null && lineStart >= fence.start) {
                if (lineStart == fence.start) {
                    val block = withoutTemplateTokens.substring(fence.start, fence.endExclusive)
                    val closingLine = fence.missingClosingLine
                    keptLines += if (closingLine == null) {
                        block
                    } else {
                        block + (if (block.endsWith('\n') || block.endsWith('\r')) "" else "\n") + closingLine
                    }
                    codeBlockDetected = true
                    codeFenceCompleted = codeFenceCompleted || closingLine != null
                    naturalTextStarted = true
                    previousPlainLine = null
                }
                continue
            }

            val sourceLine = source.value
            val trimmed = sourceLine.trim()
            val unquoted = trimmed.removePrefix(">")
            val legacyQuotePrefix = trimmed.startsWith('>') && !unquoted.startsWith('>') && (
                unquoted.isEmpty() && !naturalTextStarted &&
                    nextQuoteLine.matchAt(withoutTemplateTokens, source.range.last + 1) == null ||
                    unquoted.firstOrNull()?.isWhitespace() == false &&
                    (removedLeadingDrift || edgeTemplateTokens.containsMatchIn(unquoted))
                )
            val outputLine = if (legacyQuotePrefix) {
                stripProseTemplateTokens(unquoted, ::countTemplateTokens)
            } else {
                sourceLine
            }
            val line = outputLine.trim()
            if (line.isEmpty()) {
                if (legacyQuotePrefix) removedTemplateTokenCount += 1
                if (keptLines.isNotEmpty()) keptLines += outputLine
                previousPlainLine = null
                continue
            }
            if (line.startsWith('>') || outputLine.startsWith("    ") || outputLine.startsWith('\t')) {
                if (line.startsWith('>') && !naturalTextStarted &&
                    removedTemplateTokenCount > 0 && isPromptEcho(line, promptEcho)
                ) {
                    removedPromptEcho = true
                    continue
                }
                keptLines += outputLine
                markdownDetected = true
                naturalTextStarted = true
                previousPlainLine = null
                continue
            }
            if (roleLinePattern.matches(line)) {
                removedTemplateTokenCount += 1
                continue
            }
            if (
                isPromptEcho(line, promptEcho) && !naturalTextStarted &&
                !isStandaloneGreetingResponse(line, promptEcho, withoutTemplateTokens, removedTemplateTokenCount)
            ) {
                removedPromptEcho = true
                continue
            }
            if (userPrefixPattern.containsMatchIn(line)) {
                if (naturalTextStarted) break
                val withoutUserPrefix = userPrefixPattern.replace(line, "").trim()
                if (isPromptEcho(withoutUserPrefix, promptEcho)) removedPromptEcho = true
                continue
            }
            if (naturalTextStarted && promptInstructionEchoPrefixes.any(line::startsWith)) {
                removedPromptEcho = true
                break
            }

            val assistantText = if (assistantPrefixPattern.containsMatchIn(line)) {
                assistantPrefixPattern.replaceFirst(outputLine.trimStart(), "")
            } else {
                outputLine
            }
            val trimmedAssistantText = assistantText.trim()
            if (trimmedAssistantText.isEmpty()) {
                removedTemplateTokenCount += 1
                continue
            }
            val isMarkdown = markdownBlockMarker.containsMatchIn(trimmedAssistantText) ||
                trimmedAssistantText.any { it == '`' || it == '|' } || "](" in trimmedAssistantText ||
                assistantText.endsWith("  ")
            markdownDetected = markdownDetected || isMarkdown
            if (!isMarkdown && !naturalTextStarted && isLeadingNonJapaneseDrift(trimmedAssistantText, promptEcho)) {
                removedTemplateTokenCount += 1
                removedLeadingDrift = true
                continue
            }
            val normalizedAssistantText = trimmedAssistantText.replace(Regex("\\s+"), " ")
            if (!isMarkdown && previousPlainLine == normalizedAssistantText &&
                !isStandaloneLatexDisplayDelimiter(trimmedAssistantText)
            ) {
                removedTemplateTokenCount += 1
                continue
            }
            previousPlainLine = normalizedAssistantText.takeUnless { isMarkdown }
            keptLines += assistantText
            naturalTextStarted = true
        }

        val formatted = keptLines.dropLastWhile(String::isBlank).joinToString("\n")
        val sanitizedBeforeJapaneseSpaceNormalization = if (markdownDetected || codeBlockDetected) formatted else formatted.trim()
        val withoutLeadingPromptEcho = stripLeadingPromptEcho(sanitizedBeforeJapaneseSpaceNormalization, promptEcho)
        if (withoutLeadingPromptEcho != sanitizedBeforeJapaneseSpaceNormalization) removedPromptEcho = true
        val withoutConstrainedRepetition = collapseConstrainedRepeatedAnswer(
            value = withoutLeadingPromptEcho,
            prompt = promptEcho,
        )
        val sanitized = normalizeJapaneseInternalSpaces(withoutConstrainedRepetition)
        val sanitizerApplied = sanitized != rawOutput || removedTemplateTokenCount > 0 || removedPromptEcho || codeFenceCompleted
        return Result(rawOutput, sanitized, sanitizerApplied, removedTemplateTokenCount, removedPromptEcho, codeBlockDetected, codeFenceCompleted)
    }

    fun stripLeadingPromptEcho(value: String, prompt: String): String {
        if (prompt.isEmpty() || value.isBlank()) return value
        val lines = sourceLinePattern.findAll(value).filter { it.value.isNotBlank() }.iterator()
        if (!lines.hasNext()) return value
        val first = lines.next().value
        if (first.trimStart().startsWith('>') || first.startsWith("    ") || first.startsWith('\t') ||
            !isPromptEcho(first, prompt)
        ) return value
        return if (lines.hasNext()) value.substring(lines.next().range.first) else value
    }

    private fun collapseConstrainedRepeatedAnswer(value: String, prompt: String): String {
        if (constrainedShortAnswerMarkers.none(prompt::contains) || '\n' in value ||
            value.startsWith("    ") || value.startsWith('\t') || value.trimStart().startsWith('>')
        ) return value
        val words = value.trim().split(Regex("\\s+")).filter(String::isNotBlank)
        if (words.size !in 2..4 || words.distinct().size != 1) return value
        val answer = words.first()
        val codePoints = answer.codePointCount(0, answer.length)
        return if (codePoints in 1..8) answer else value
    }

    fun normalizeJapaneseInternalSpaces(value: String): String {
        if (' ' !in value) return value
        return mapMarkdownProse(value, ::normalizeJapaneseProseSpaces)
    }

    private fun normalizeJapaneseProseSpaces(value: String): String {
        val normalized = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            if (
                codePoint == HALF_WIDTH_SPACE_CODE_POINT &&
                normalized.lastCodePointOrNull()?.isJapaneseTextCodePoint() == true &&
                value.nextCodePointOrNull(index + Character.charCount(codePoint))?.isJapaneseTextCodePoint() == true
            ) {
                index += Character.charCount(codePoint)
                continue
            }
            normalized.appendCodePoint(codePoint)
            index += Character.charCount(codePoint)
        }
        return normalized.toString()
    }

    private fun isPromptEcho(line: String, prompt: String): Boolean {
        if (prompt.isEmpty()) return false
        val normalizedLine = line.removePrefix(">").trim().removeSurrounding("(", ")").trim()
        return normalizedLine == prompt
    }

    private fun isStandaloneGreetingResponse(
        line: String,
        prompt: String,
        rawWithoutTemplateTokens: String,
        removedTemplateTokenCount: Int,
    ): Boolean {
        if (removedTemplateTokenCount > 0) return false
        if (line != prompt || prompt !in standaloneGreetingResponses) return false
        if (rawWithoutTemplateTokens.trim().trimStart('>').trim() != prompt) return false
        val meaningfulLines = rawWithoutTemplateTokens.lines()
            .map { it.trim().trimStart('>').trim() }
            .filter { it.isNotEmpty() && !roleLinePattern.matches(it) }
        return meaningfulLines.size == 1 && meaningfulLines.first() == prompt
    }

    private fun isLeadingNonJapaneseDrift(line: String, prompt: String): Boolean {
        if (!containsJapanese(prompt) || containsJapanese(line)) return false
        val normalized = line.trim().lowercase()
        val englishPrelude = normalized.startsWith("sure,") || normalized.startsWith("sure.") ||
            normalized.startsWith("here is") || normalized.startsWith("here's") ||
            normalized.startsWith("of course") || normalized.startsWith("certainly") ||
            normalized.startsWith("the answer is")
        val multilingualDrift = line.any { char -> Character.isLetter(char) && !char.isLatinLetter() }
        return englishPrelude || multilingualDrift
    }

    private fun containsJapanese(value: String): Boolean = value.any { char ->
        val block = Character.UnicodeBlock.of(char)
        block == Character.UnicodeBlock.HIRAGANA || block == Character.UnicodeBlock.KATAKANA ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
    }

    private fun Char.isLatinLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'
    private fun StringBuilder.lastCodePointOrNull(): Int? = if (isEmpty()) null else codePointBefore(length)
    private fun String.nextCodePointOrNull(index: Int): Int? = if (index in indices) codePointAt(index) else null
    private fun Int.isJapaneseTextCodePoint(): Boolean =
        this in 0x3040..0x309F || this in 0x30A0..0x30FF || this in 0x3400..0x4DBF ||
            this in 0x4E00..0x9FFF || this in 0xF900..0xFAFF

    private val constrainedShortAnswerMarkers = listOf(
        "だけ答えて",
        "一度だけ",
        "一語",
        "一文字",
        "二文字",
    )

    // A reciprocal greeting may legitimately be identical to a complete user utterance.
    // Keep this set deliberately narrow: arrivals/departures and task prompts are not reciprocal.
    private val standaloneGreetingResponses = setOf("ありがとう", "ありがとう。") +
        listOf(
            "こんにちは", "こんばんは", "おはよう", "おはようございます",
            "おやすみ", "おやすみなさい", "またね", "また明日", "じゃあね", "バイバイ",
        ).flatMap { greeting ->
            listOf("", "。", "！", "!").map { punctuation -> greeting + punctuation }
        }

    private const val HALF_WIDTH_SPACE_CODE_POINT = 0x0020
}
