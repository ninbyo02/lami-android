package io.github.ninbyo02.lami.tts

internal object SpeechQualityWordBoundary {
    fun standalone(word: String, reviewed: Boolean): Boolean =
        if (reviewed) word.any(Char::isDigit) && word.none(Char::isLetter)
        else word.length == 1 || word.any(Char::isDigit)

    /** Boundary checks also prevent a reading for a short noun changing a longer compound. */
    fun ranges(source: String, word: String): List<IntRange> {
        if (word.isBlank() || word.length > source.length) return emptyList()
        val tokens = JapaneseMorphology.tokenize(source)
        val starts = tokens.map { it.position }.toSet()
        val ends = tokens.map { it.position + it.surface.length }.toSet()
        val result = mutableListOf<IntRange>()
        var at = source.indexOf(word)
        while (at >= 0) {
            val end = at + word.length
            if (at in starts && end in ends &&
                !(word.first().isDigit() && source.getOrNull(at - 1)?.isDigit() == true) &&
                !(word.last().isDigit() && source.getOrNull(end)?.isDigit() == true)) result += at until end
            at = source.indexOf(word, end)
        }
        return result
    }

}
