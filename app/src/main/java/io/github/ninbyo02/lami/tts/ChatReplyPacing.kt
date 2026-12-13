package io.github.ninbyo02.lami.tts

/** Retains source layout until audio rendering; these breaks never delay LLM output. */
internal object ChatReplyPacing {
    const val EXAMPLE_PAUSE_MILLIS = 350
    const val COMMA_PAUSE_MILLIS = 250
    const val SENTENCE_PAUSE_MILLIS = 350
    const val LINE_PAUSE_MILLIS = 400
    const val PARAGRAPH_PAUSE_MILLIS = 650
    private val lineBreaks = Regex("\n+")
    private const val EXAMPLE_LABEL = "たとえば。"
    private const val COMMA = "、"
    private const val OPENERS = "（(「『【［["
    private const val CLOSERS = "）)」』】］]"
    private val exampleOpening = Regex("(?<![\\p{L}\\p{N}])れい、")

    private fun normalizedLines(text: String) = text.replace("\r\n", "\n").replace('\r', '\n')

    fun breakCount(text: String): Int = normalizedLines(text).count { it == '\n' }.coerceAtMost(2)

    fun retainLayout(raw: String, speech: String): String {
        val source = normalizedLines(raw)
        if (speech.isBlank()) return "\n".repeat(breakCount(source))
        val leading = breakCount(source.takeWhile(Char::isWhitespace))
        val trailing = breakCount(source.takeLastWhile(Char::isWhitespace))
        return "\n".repeat(leading) + speech.trim() + "\n".repeat(trailing)
    }

    fun splitLayout(text: String, splitSpeech: (String) -> List<String>): List<String> = buildList {
        val source = normalizedLines(text)
        var cursor = 0
        for (match in lineBreaks.findAll(source)) {
            addAll(splitSpeech(source.substring(cursor, match.range.first)))
            add("\n".repeat(match.value.length.coerceAtMost(2)))
            cursor = match.range.last + 1
        }
        addAll(splitSpeech(source.substring(cursor)))
    }

    fun minimumGapMillis(breaks: Int): Int = when {
        breaks >= 2 -> PARAGRAPH_PAUSE_MILLIS
        breaks == 1 -> LINE_PAUSE_MILLIS
        else -> 0
    }

    fun additionalSilenceFrames(breaks: Int, previousQuietFrames: Int, hasSpeech: Boolean): Int =
        additionalSilenceFrames(breaks, previousQuietFrames, hasSpeech, afterExample = false)

    fun additionalSilenceFrames(breaks: Int, previousQuietFrames: Int, hasSpeech: Boolean, afterExample: Boolean): Int {
        return additionalSilenceFrames(breaks, previousQuietFrames, hasSpeech, afterExample, afterComma = false)
    }

    fun additionalSilenceFrames(breaks: Int, previousQuietFrames: Int, hasSpeech: Boolean, afterExample: Boolean, afterComma: Boolean): Int {
        val gap = maxOf(minimumGapMillis(breaks), if (afterExample) EXAMPLE_PAUSE_MILLIS else 0,
            if (afterComma) COMMA_PAUSE_MILLIS else 0)
        return if (!hasSpeech) 0 else (gap * LamiPcmContract.SAMPLE_RATE / 1_000 - previousQuietFrames).coerceAtLeast(0)
    }

    fun isExampleLabel(text: String): Boolean = text.trim() == EXAMPLE_LABEL
    fun isComma(text: String): Boolean = text == COMMA
    fun endsSentence(text: String): Boolean =
        text.trimEnd { it.isWhitespace() || it in CLOSERS }.lastOrNull()?.let { it in "。.!！?？" } == true

    /** A tiny opening such as "はい、" provides less playback time for the next synthesis. */
    fun cpuOpeningReserveMillis(frames: Int): Long {
        if (frames >= LamiPcmContract.SAMPLE_RATE * 5 / 2) return 0L
        val duration = frames * 1_000L / LamiPcmContract.SAMPLE_RATE
        return maxOf(650L, 1_400L - duration)
    }

    /** Complete each aside or quotation before synthesis, instead of sending an open fragment. */
    fun splitCommaPauses(text: String): List<String> {
        if (COMMA !in text) return if (text.hasSpeechLettersOrDigits()) listOf(balanceFragment(text)) else emptyList()
        val result = mutableListOf<String>()
        for ((index, part) in text.split(COMMA).withIndex()) {
            if (index > 0) result += COMMA
            if (part.hasSpeechLettersOrDigits()) result += balanceFragment(part.trim())
        }
        return result
    }

    private fun balanceFragment(text: String): String {
        val prefix = StringBuilder()
        val output = StringBuilder()
        val expected = ArrayDeque<Char>()
        for (char in text) {
            val opening = OPENERS.indexOf(char)
            val closing = CLOSERS.indexOf(char)
            when {
                opening >= 0 -> { expected.addLast(CLOSERS[opening]); output.append(char) }
                closing >= 0 -> {
                    while (expected.isNotEmpty() && expected.last() != char) output.append(expected.removeLast())
                    if (expected.isNotEmpty()) expected.removeLast() else prefix.insert(0, OPENERS[closing])
                    output.append(char)
                }
                else -> output.append(char)
            }
        }
        while (expected.isNotEmpty()) output.append(expected.removeLast())
        return prefix.toString() + output
    }

    /** Extract labels anywhere in a clause, keeping their aside with the following body. */
    fun splitExampleOpening(text: String): List<String> {
        val labels = exampleOpening.findAll(text).toList()
        if (labels.isEmpty()) return listOf(text)
        val result = mutableListOf<String>()
        var cursor = 0
        var opening = ""
        for (label in labels) {
            val before = opening + text.substring(cursor, label.range.first)
            var end = before.length
            while (end > 0 && (before[end - 1].isWhitespace() || before[end - 1] in OPENERS)) end--
            val head = before.take(end)
            if (head.hasSpeechLettersOrDigits()) result += balanceFragment(head.trim())
            result += EXAMPLE_LABEL
            opening = before.substring(end)
            cursor = label.range.last + 1
        }
        val body = opening + text.substring(cursor)
        if (body.hasSpeechLettersOrDigits()) result += balanceFragment(body.trim())
        return result
    }

    fun prepare(phrase: String, parts: List<FloatArray>): ChatReplyPcm {
        require(phrase.isNotBlank())
        val prepared = ChatReplyPcm.prepare(parts, trailingPauseMillis = 160)
        // This is the sentence's rest, not a wait before its first samples.
        // Existing line/paragraph spacing counts this tail instead of adding it twice.
        return if (endsSentence(phrase)) {
            prepared.withMinimumTrailingPauseMillis(SENTENCE_PAUSE_MILLIS)
        } else prepared
    }
}
