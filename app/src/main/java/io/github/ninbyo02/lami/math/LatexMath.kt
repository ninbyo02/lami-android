package io.github.ninbyo02.lami.math

internal data class LatexMath(
    val start: Int,
    val end: Int,
    val tex: String,
    val display: Boolean,
)

private const val MAX_FORMULAS = 32
private const val MAX_FORMULA_LENGTH = 4_096
private const val BACKTICK = '\u0060'
private val displayEnvironment = Regex("""\\begin\{(align\*?|aligned|gather\*?|gathered|split|equation\*?|multline\*?)\}""")

/** Finds complete math in a prose segment. Fenced code is separated by the chat parser. */
internal fun findLatexMath(text: String): List<LatexMath> = buildList {
    var index = 0
    while (index < text.length && size < MAX_FORMULAS) {
        val math = when (text[index]) {
            '\\' -> when {
                text.startsWith("\\(", index) -> delimitedMath(text, index, "\\)", display = false)
                text.startsWith("\\[", index) -> delimitedMath(text, index, "\\]", display = true)
                else -> environmentMath(text, index)
            }
            '$' -> dollarMath(text, index)
            else -> null
        }
        if (math != null) {
            add(math)
            index = math.end
        } else {
            index = when (text[index]) {
                '\\' -> index + 2
                '$' -> index + text.runLength(index)
                BACKTICK -> endOfCodeSpan(text, index)
                else -> index + 1
            }
        }
    }
}

private fun dollarMath(text: String, start: Int): LatexMath? {
    return when (text.runLength(start)) {
        1 -> {
            if (text.getOrNull(start + 1)?.isWhitespace() != false) return null
            delimitedMath(text, start, "$", display = false)
        }
        2 -> delimitedMath(text, start, "$$", display = true)
        else -> null
    }
}

private fun delimitedMath(text: String, start: Int, closing: String, display: Boolean): LatexMath? {
    val contentStart = start + closing.length
    val limit = minOf(text.length, contentStart + MAX_FORMULA_LENGTH + closing.length)
    var end = contentStart
    while (end < limit) {
        if (!display && text[end] == '\n') return null
        if (closing == "$" && text[end] == BACKTICK && !text.isEscaped(end)) return null
        if (text.startsWith(closing, end) && !text.isEscaped(end)) {
            if (closing[0] == '$') {
                if (text.runLength(end) != closing.length || end == contentStart) return null
                if (!display && (text[end - 1].isWhitespace() || text.getOrNull(end + 1)?.isDigit() == true)) {
                    return null
                }
            }
            val tex = text.substring(contentStart, end).trim()
            return if (tex.isEmpty()) null else LatexMath(start, end + closing.length, tex, display)
        }
        end++
    }
    return null
}

private fun environmentMath(text: String, start: Int): LatexMath? {
    val open = displayEnvironment.matchAt(text, start) ?: return null
    val closing = "\\end{${open.groupValues[1]}}"
    val end = text.indexOf(closing, open.range.last + 1)
    if (end < 0 || end - start > MAX_FORMULA_LENGTH) return null
    val after = end + closing.length
    return LatexMath(start, after, text.substring(start, after), display = true)
}

private fun endOfCodeSpan(text: String, start: Int): Int {
    val count = text.runLength(start)
    var next = start + count
    while (next < text.length) {
        next = text.indexOf(BACKTICK, next)
        if (next == -1) break
        val closingCount = text.runLength(next)
        if (closingCount == count) return next + count
        next += closingCount
    }
    return start + count
}

private fun String.runLength(start: Int): Int {
    var end = start + 1
    while (getOrNull(end) == this[start]) end++
    return end - start
}

internal fun String.isEscaped(index: Int): Boolean {
    var previous = index - 1
    while (getOrNull(previous) == '\\') previous--
    return (index - previous - 1) % 2 != 0
}
