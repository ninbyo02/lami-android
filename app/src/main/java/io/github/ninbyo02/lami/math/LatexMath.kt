package io.github.ninbyo02.lami.math

internal data class LatexMath(
    val start: Int,
    val end: Int,
    val tex: String,
    val display: Boolean,
    val hasClosingDelimiter: Boolean = true,
)

internal data class LatexScan(val formulas: List<LatexMath>, val pendingStart: Int? = null)

private const val MAX_FORMULAS = 32
private const val MAX_FORMULA_LENGTH = 4_096
private const val BACKTICK = '\u0060'
private val displayEnvironment = Regex("""\\begin\{(align\*?|aligned|gather\*?|gathered|split|equation\*?|multline\*?)\}""")
private val rowBreak = Regex("""\\\\(?:\s*\[[+-]?(?:\d+(?:\.\d+)?|\.\d+)[a-z]{2}\])?""")
private val equationTag = Regex("""\\tag\*?\{[^{}]*\}\s*$""")

/** Finds complete math in a prose segment. Fenced code is separated by the chat parser. */
internal fun findLatexMath(text: String): List<LatexMath> = scanLatexMath(text).formulas

/** Completed replies are length-bounded by the verifier and can have more math than the renderer displays. */
internal fun findLatexMathForVerification(text: String): List<LatexMath> =
    scanLatexMath(text, holdIncomplete = false, limit = Int.MAX_VALUE).formulas

internal fun LatexMath.isClosedInStream(text: String): Boolean =
    hasClosingDelimiter && !closingDollarMayChange(text, this)

internal fun isStandaloneLatexDisplayDelimiter(line: String): Boolean =
    line == "$$" || line == "\\[" || line == "\\]" ||
        displayEnvironment.matches(line) ||
        line.startsWith("\\end{") && displayEnvironment.matches(line.replaceFirst("\\end", "\\begin"))

/** Retains the lookahead for a dollar delimiter when the displayed reply is trimmed. */
internal fun String.keepTrailingMathLineBreak(source: String): String {
    if (!endsWith('$')) return this
    val lastNonSpace = source.indexOfLast { !it.isWhitespace() }
    if (source.getOrNull(lastNonSpace) != '$') return this
    val hasLineBreak = source.indexOf('\n', lastNonSpace + 1) >= 0 ||
        source.indexOf('\r', lastNonSpace + 1) >= 0
    return if (hasLineBreak) this + '\n' else this
}

internal fun scanLatexMath(text: String, holdIncomplete: Boolean = false): LatexScan =
    scanLatexMath(text, holdIncomplete, MAX_FORMULAS)

/** Allows the chat to prepare its renderer as soon as a streamed equation starts. */
internal fun shouldPrepareLatexMath(text: String): Boolean {
    val scan = scanLatexMath(text, holdIncomplete = true, limit = 1)
    if (scan.formulas.isNotEmpty()) return true
    val start = scan.pendingStart ?: return false
    return text.startsWith("$$", start) || text.startsWith("\\(", start) || text.startsWith("\\[", start) ||
        displayEnvironment.matchAt(text, start) != null
}

private fun scanLatexMath(text: String, holdIncomplete: Boolean, limit: Int): LatexScan {
    if ('$' !in text && '\\' !in text) return LatexScan(emptyList())
    val formulas = mutableListOf<LatexMath>()
    var index = 0
    while (index < text.length && formulas.size < limit) {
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
            if (holdIncomplete && closingDollarMayChange(text, math)) return LatexScan(formulas, index)
            formulas.add(math)
            index = math.end
        } else {
            if (holdIncomplete && hasPendingDelimiter(text, index)) return LatexScan(formulas, index)
            index = when (text[index]) {
                '\\' -> index + 2
                '$' -> index + text.runLength(index)
                BACKTICK -> endOfCodeSpan(text, index)
                else -> index + 1
            }
        }
    }
    return LatexScan(formulas)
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
            if (closing == "$$" && startsAnotherDisplayBlock(text, end)) {
                // A new display opener can follow an omitted closing delimiter.
                val bodyEnd = text.substring(contentStart, end).trimEnd().length + contentStart
                val tex = text.substring(contentStart, bodyEnd).trimStart()
                if (tex.isNotEmpty()) return LatexMath(start, bodyEnd, tex, display = true, hasClosingDelimiter = false)
            }
            val tex = text.substring(contentStart, end).trim()
            return if (tex.isEmpty()) null else LatexMath(start, end + closing.length, tex, display)
        }
        end++
    }
    return null
}

private fun startsAnotherDisplayBlock(text: String, index: Int): Boolean {
    val lineStart = text.lastIndexOf('\n', index - 1) + 1
    if (text.substring(lineStart, index).isNotBlank()) return false
    val after = index + 2
    val lineEnd = text.indexOf('\n', after).let { if (it < 0) text.length else it }
    val tail = text.substring(after, lineEnd).trimStart()
    if (tail.isEmpty()) return false
    return tail.startsWith('\\') || (tail.endsWith("$$") && tail.any { it in "=+-^" })
}

private fun closingDollarMayChange(text: String, math: LatexMath): Boolean {
    if (text[math.start] != '$' || text.getOrNull(math.end - 1) != '$') return false
    return if (math.display) text.indexOf('\n', math.end) < 0 else math.end == text.length
}

private fun hasPendingDelimiter(text: String, index: Int): Boolean {
    if (text.length - index > MAX_FORMULA_LENGTH) return false
    return when (text[index]) {
        '$' -> when (text.runLength(index)) {
            1 -> text.getOrNull(index + 1)?.isWhitespace() != true &&
                text.indexOf('\n', index) < 0 && text.indexOf(BACKTICK, index) < 0
            2 -> true
            else -> false
        }
        '\\' -> text.startsWith("\\[", index) ||
            text.startsWith("\\(", index) && text.indexOf('\n', index) < 0 ||
            displayEnvironment.matchAt(text, index) != null ||
            index >= text.length - "\\begin{aligned}".length &&
            ("\\begin{aligned}".startsWith(text.substring(index)) || index == text.lastIndex)
        else -> false
    }
}

private fun environmentMath(text: String, start: Int): LatexMath? {
    val open = displayEnvironment.matchAt(text, start) ?: return null
    val closing = "\\end{${open.groupValues[1]}}"
    val end = text.indexOf(closing, open.range.last + 1)
    if (end < 0 || end - start > MAX_FORMULA_LENGTH) return null
    val after = end + closing.length
    return LatexMath(start, after, text.substring(start, after), display = true)
}

internal fun latexRows(tex: String): List<String> {
    val uncommented = tex.lineSequence().joinToString("\n") { line ->
        val comment = line.indices.firstOrNull { line[it] == '%' && !line.isEscaped(it) }
        if (comment == null) line else line.take(comment)
    }.trim()
    val environment = displayEnvironment.matchAt(uncommented, 0)
    val body = if (environment != null) {
        val closing = "\\end{${environment.groupValues[1]}}"
        if (uncommented.endsWith(closing)) {
            uncommented.substring(environment.range.last + 1, uncommented.length - closing.length)
        } else {
            uncommented
        }
    } else {
        uncommented
    }
    return rowBreak.split(body)
        .map { it.replace("&", " ").replace(equationTag, "").trim() }
        .filter(String::isNotEmpty)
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
