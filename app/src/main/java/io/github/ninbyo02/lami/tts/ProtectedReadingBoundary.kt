package io.github.ninbyo02.lami.tts

/** Indexed look-ahead for known readings; does not allocate substrings per token callback. */
internal class ProtectedReadingBoundary(words: Collection<String>, private val ignoreCase: Boolean = false) {
    private data class Prefix(val text: String, val words: List<String>)
    private val endings: Map<Char, List<Prefix>>

    init {
        val prefixes = linkedMapOf<String, MutableSet<String>>()
        for (word in words.distinct()) for (length in 1 until word.length) {
            prefixes.getOrPut(word.take(length)) { linkedSetOf() }.add(word)
        }
        endings = prefixes.entries.groupBy({ key(it.key.last()) }, { Prefix(it.key, it.value.toList()) })
    }

    fun splits(text: String, boundary: Int): Boolean {
        if (boundary <= 0 || boundary > text.length) return false
        return endings[key(text[boundary - 1])].orEmpty().any { prefix ->
            val start = boundary - prefix.text.length
            start >= 0 && text.regionMatches(start, prefix.text, 0, prefix.text.length, ignoreCase) &&
                prefix.words.any { word -> text.regionMatches(start, word, 0, minOf(word.length, text.length - start), ignoreCase) }
        }
    }

    fun pendingStart(text: String, end: Int = text.length): Int? {
        if (end == 0) return null
        return endings[key(text[end - 1])].orEmpty().mapNotNull { prefix ->
            val start = end - prefix.text.length
            start.takeIf { it >= 0 && text.regionMatches(it, prefix.text, 0, prefix.text.length, ignoreCase) }
        }.minOrNull()
    }

    private fun key(char: Char): Char = if (ignoreCase) char.lowercaseChar() else char
}
