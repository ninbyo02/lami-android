package io.github.ninbyo02.lami.tts

/**
 * Keeps enough sentence context for the original LAMI voice while bounding streamed text.
 * Uses the original runtime's grapheme boundaries and punctuation preferences. Output offsets
 * are UTF-16 indices, while the 32-character budget counts Unicode code points.
 */
internal object QwenRealtimePhrasePolicy {
    const val MIN_CODE_POINTS = 12
    const val MAX_CODE_POINTS = LamiQwenTextChunks.MAX_CODE_POINTS

    private const val JAPANESE_LETTERS = """\p{sc=Han}\p{sc=Hiragana}\p{sc=Katakana}ー々"""
    private val openingPhrase = Regex(
        "^(?:[$JAPANESE_LETTERS]{${MIN_CODE_POINTS - 1},${MAX_CODE_POINTS - 1}}[。！？!?]|" +
            "[$JAPANESE_LETTERS]{8,${MAX_CODE_POINTS - 1}}[、，](?=[$JAPANESE_LETTERS]))",
    )

    fun splitChatPartial(text: String, opening: Boolean, shortPhrases: Boolean = false): List<String> {
        if (shortPhrases) {
            // This complete acknowledgement is already synthesized as its own comma part.
            // Send it when the following grapheme is confirmed instead of waiting for 32 characters.
            if (opening && text.startsWith("はい、") && text.length > 3 &&
                3 in LamiQwenTextChunks.characterBoundaries(text)) {
                return listOf(text.substring(0, 3)) + split(text.substring(3), final = false, shortPhrases = true)
            }
            return split(text, final = false, shortPhrases = true)
        }
        if (opening) {
            // Keep short greetings with the next sentence to avoid the model's noisy short-utterance tail.
            val end = openingPhrase.find(text)?.range?.last?.plus(1)
            if (end != null && end in LamiQwenTextChunks.characterBoundaries(text)) {
                return listOf(text.substring(0, end)) + split(text.substring(end), final = false)
            }
        }
        return split(text, final = false)
    }

    fun nextBoundary(text: String, shortPhrases: Boolean = false): Int? {
        if (text.isEmpty()) return null
        // A cumulative callback may stop between the two UTF-16 units of a code point.
        val usableEnd = if (text.last().isHighSurrogate()) text.lastIndex else text.length
        val availablePoints = text.codePointCount(0, usableEnd)
        val quantities = if (shortPhrases) LamiSupertonicJapaneseText.quantityRanges(text) else emptyList()
        val numericTokens = SpeechIsoDateTime.streamingTokenRanges(text) + SpeechJapaneseDateTime.streamingTokenRanges(text) + quantities
        val inlineCodes = SpeechInlineCode.protectedRanges(text)
            .filter { text.codePointCount(it.first, it.last + 1) <= MAX_CODE_POINTS }
        val usable = text.substring(0, usableEnd)
        val places = LamiPostalPronunciation.scanIfPrepared(usable, keepPending = true)
        val contextual = LamiContextualPronunciation.scan(usable, keepPending = true)
        val quantityPrefix = if (shortPhrases) LamiSupertonicJapaneseText.pendingQuantityStart(usable) else null
        val readingPrefix = listOfNotNull(places.pendingStart, contextual.pendingStart, quantityPrefix)
            .filter { text.codePointCount(it, usableEnd) < MAX_CODE_POINTS }.minOrNull()
        val candidates = LamiQwenTextChunks.characterBoundaries(text).drop(1)
            .takeWhile { end -> end <= usableEnd && text.codePointCount(0, end) <= MAX_CODE_POINTS }
            .filterNot { end -> numericTokens.any { end > it.first && end <= it.last } }
            .filterNot { end -> inlineCodes.any { end > it.first && end <= it.last } }
            .filterNot { end -> places.places.any { it.splits(end) && text.codePointCount(it.start, it.end) <= MAX_CODE_POINTS } ||
                contextual.readings.any { end > it.context.first && end <= it.context.last &&
                    text.codePointCount(it.context.first, it.context.last + 1) <= MAX_CODE_POINTS } ||
                readingPrefix != null && end > readingPrefix }
            .filterNot { end -> shortPhrases && LamiSupertonicJapaneseText.splitsReading(text, end) }
        // An open parenthetical fragment can produce speech that omits its contents.
        // Preserve the complete aside for Light5, while keeping the hard text budget.
        val insideParentheses = if (shortPhrases) parentheticalInteriors(text) else emptySet()
        val contextCandidates = candidates.filterNot { it in insideParentheses }
        val substantial = contextCandidates.filter { text.codePointCount(0, it) >= if (shortPhrases) 3 else MIN_CODE_POINTS }
        if (shortPhrases) {
            substantial.firstOrNull { LamiQwenTextChunks.boundaryPriority(text, 0, it) == 2 }?.let { return it }
            substantial.firstOrNull { end ->
                end < usableEnd && text.codePointCount(0, end) >= 8 &&
                    LamiQwenTextChunks.boundaryPriority(text, 0, end) == 1
            }?.let { return it }
        }
        // The rightmost complete sentence retains nearby short greetings and their context.
        substantial.lastOrNull { LamiQwenTextChunks.boundaryPriority(text, 0, it) == 2 }
            ?.let { return it }
        // A comma alone is not enough to start a separate utterance. One grapheme of
        // lookahead also prevents a hard cut through an unfinished emoji/combining sequence.
        if (availablePoints <= MAX_CODE_POINTS) return null
        substantial.lastOrNull { LamiQwenTextChunks.boundaryPriority(text, 0, it) == 1 }
            ?.let { return it }
        // Oversized or malformed parentheses must not hold the rest of a reply indefinitely.
        return contextCandidates.lastOrNull() ?: candidates.lastOrNull()
    }

    private fun parentheticalInteriors(text: String): Set<Int> {
        val openers = "（(［[【"
        val closers = "）)］]】"
        val stack = ArrayDeque<Char>()
        return buildSet {
            for ((index, character) in text.withIndex()) {
                val opening = openers.indexOf(character)
                val closing = closers.indexOf(character)
                if (opening >= 0) stack.addLast(closers[opening])
                else if (closing >= 0 && stack.lastOrNull() == character) stack.removeLast()
                if (stack.isNotEmpty()) add(index + 1)
            }
        }
    }

    /** Final short replies stay whole, including replies containing several short sentences. */
    fun split(text: String, final: Boolean = true, shortPhrases: Boolean = false): List<String> {
        val result = mutableListOf<String>()
        var consumed = 0
        while (consumed < text.length) {
            val tail = text.substring(consumed)
            if (final && tail.codePointCount(0, tail.length) <= MAX_CODE_POINTS) {
                result += tail
                break
            }
            val length = nextBoundary(tail, shortPhrases)
            if (length == null) {
                // A single oversized grapheme cannot fit the original text/audio budget.
                // Do not split or drop it silently; ordinary incomplete partials remain held.
                require(!final) { "A Qwen speech character exceeds the text chunk budget" }
                break
            }
            result += tail.substring(0, length)
            consumed += length
        }
        return result
    }
}
