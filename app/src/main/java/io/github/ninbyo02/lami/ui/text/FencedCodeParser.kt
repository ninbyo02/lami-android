package io.github.ninbyo02.lami.ui.text

import io.github.ninbyo02.lami.math.findLatexMath

sealed class Segment {
    data class Text(val text: String) : Segment()
    data class Code(
        val lang: String?,
        val code: String,
        val isClosed: Boolean = true,
        val htmlFileName: String? = null,
        val pcHtmlPath: String? = null,
    ) : Segment()
}

internal const val UNEXECUTED_EDIT_WARNING = "編集指示が実行されませんでした。この出力は完成したHTMLではありません。"

private data class OpeningFence(val lang: String?, val marker: String, val inlineCode: String? = null)

internal data class MarkdownCodeFence(
    val start: Int,
    val endExclusive: Int,
    val isClosed: Boolean,
    val missingClosingLine: String? = null,
)

private val potentialFenceLines = Regex("""(?m)^([ \t]*(?:>[ \t]*)*)([`~]{3}[^\r\n]*)""")

/** Finds code fences without rebuilding their source or normalizing line endings. */
internal fun fencedMarkdownCodeRanges(text: String): Sequence<MarkdownCodeFence> = sequence {
    var openingFence: OpeningFence? = null
    var openingStart = 0
    var openingQuoteDepth = 0
    var openingPrefix = ""
    for (match in potentialFenceLines.findAll(text)) {
        val (prefix, line) = match.destructured
        val quoteDepth = prefix.count { it == '>' }
        val open = openingFence
        if (open == null) {
            openingFence = parseOpeningFence(line) ?: continue
            openingStart = match.range.first
            openingQuoteDepth = quoteDepth
            openingPrefix = prefix
        } else if (quoteDepth == openingQuoteDepth && isClosingFence(line, open.marker)) {
            yield(MarkdownCodeFence(openingStart, match.range.last + 1, isClosed = true))
            openingFence = null
        }
    }
    openingFence?.let { fence ->
        yield(MarkdownCodeFence(openingStart, text.length, isClosed = false, missingClosingLine = openingPrefix + fence.marker))
    }
}

fun parseFencedCodeSegments(input: String): List<Segment> {
    if (input.isEmpty()) {
        return listOf(Segment.Text(input))
    }
    if (isHtmlCode(lang = null, code = input)) {
        return listOf(Segment.Code(lang = "html", code = input))
    }

    val lines = input.split("\n")
    val segments = mutableListOf<Segment>()
    val textBuffer = StringBuilder()
    var index = 0
    var foundExplicitFence = false

    while (index < lines.size) {
        val line = lines[index]
        if (line.trimStart().startsWith("<tool_call>", ignoreCase = true)) {
            if (textBuffer.isNotEmpty()) {
                segments.add(Segment.Text(textBuffer.toString()))
                textBuffer.clear()
            }
            foundExplicitFence = true
            val end = (index until lines.size).firstOrNull { lines[it].trimEnd().endsWith("</tool_call>", ignoreCase = true) }
            segments.add(Segment.Text(UNEXECUTED_EDIT_WARNING))
            segments.add(Segment.Code("未実行の編集指示", lines.subList(index, (end ?: lines.lastIndex) + 1).joinToString("\n"), end != null))
            index = (end ?: lines.lastIndex) + 1
            continue
        }
        val openingFence = parseOpeningFence(line)

        if (openingFence == null) {
            appendLine(textBuffer, line)
            index++
            continue
        }
        foundExplicitFence = true

        var closingIndex = -1
        var searchIndex = index + 1
        while (searchIndex < lines.size) {
            if (isClosingFence(lines[searchIndex], openingFence.marker)) {
                closingIndex = searchIndex
                break
            }
            searchIndex++
        }

        if (textBuffer.isNotEmpty()) {
            segments.add(Segment.Text(textBuffer.toString()))
            textBuffer.clear()
        }

        if (closingIndex == -1) {
            val code = (listOfNotNull(openingFence.inlineCode) + lines.subList(index + 1, lines.size)).joinToString("\n")
            segments.add(Segment.Code(openingFence.lang, code, isClosed = false))
            index = lines.size
        } else {
            val code = (listOfNotNull(openingFence.inlineCode) + lines.subList(index + 1, closingIndex)).joinToString("\n")
            segments.add(Segment.Code(openingFence.lang, code))
            index = closingIndex + 1
        }
    }

    if (textBuffer.isNotEmpty()) {
        segments.add(Segment.Text(textBuffer.toString()))
    }

    return if (foundExplicitFence) {
        segments
    } else {
        parseImplicitCodeSegments(input)
    }
}

private fun parseOpeningFence(line: String): OpeningFence? {
    val trimmed = line.trim()
    val markerChar = trimmed.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return null
    val marker = trimmed.takeWhile { it == markerChar }.takeIf { it.length >= 3 } ?: return null
    val suffix = trimmed.drop(marker.length).trim()
    // Older stored replies may have lost the newline after the HTML language tag.
    Regex("^(html|htm|text/html)[ \\t]*(<.*)$", RegexOption.IGNORE_CASE).matchEntire(suffix)?.let {
        return OpeningFence(lang = it.groupValues[1], marker = marker, inlineCode = it.groupValues[2])
    }
    if (markerChar == '`' && suffix.contains('`')) {
        return null
    }
    return OpeningFence(lang = suffix.substringBefore(' ').substringBefore('\t').ifBlank { null }, marker = marker)
}

private fun isClosingFence(line: String, openingMarker: String): Boolean {
    val trimmed = line.trim()
    val marker = trimmed.takeWhile { it == openingMarker.first() }
    return marker.length >= openingMarker.length && trimmed.drop(marker.length).isBlank()
}

private fun appendLine(buffer: StringBuilder, line: String) {
    if (buffer.isNotEmpty()) {
        buffer.append("\n")
    }
    buffer.append(line)
}

private fun parseImplicitCodeSegments(input: String): List<Segment> {
    if (isHtmlCode(lang = null, code = input)) {
        return listOf(Segment.Code(lang = "html", code = input))
    }
    val lines = input.split("\n")
    val displayMath = findLatexMath(input).filter { math ->
        val startOfLine = input.lastIndexOf('\n', math.start - 1) + 1
        math.display && !input.startsWith("    ", startOfLine) && input.getOrNull(startOfLine) != '\t'
    }
    var lineStart = 0
    var mathIndex = 0
    val codeLikeLines = lines.map { line ->
        val lineEnd = lineStart + line.length
        while (displayMath.getOrNull(mathIndex)?.end?.let { it <= lineStart } == true) mathIndex++
        val inMath = displayMath.getOrNull(mathIndex)?.start?.let { it < lineEnd } == true
        lineStart = lineEnd + 1
        !inMath && isImplicitCodeLikeLine(line)
    }
    val segments = mutableListOf<Segment>()
    val textBuffer = StringBuilder()
    val codeBuffer = StringBuilder()
    var inCodeBlock = false
    var codeLikeLineCount = 0

    fun flushCodeBuffer() {
        if (codeBuffer.isEmpty()) {
            inCodeBlock = false
            codeLikeLineCount = 0
            return
        }
        val bufferedCode = codeBuffer.toString()
        if (codeLikeLineCount >= 2) {
            segments.add(Segment.Code(lang = null, code = bufferedCode))
        } else {
            appendLine(textBuffer, bufferedCode)
        }
        codeBuffer.clear()
        inCodeBlock = false
        codeLikeLineCount = 0
    }

    lines.forEachIndexed { index, line ->
        val isCodeLike = codeLikeLines[index]
        if (inCodeBlock) {
            if (isCodeLike || line.isBlank()) {
                appendLine(codeBuffer, line)
                if (isCodeLike) codeLikeLineCount += 1
            } else {
                flushCodeBuffer()
                appendLine(textBuffer, line)
            }
            return@forEachIndexed
        }

        val shouldStartCodeBlock = isCodeLike && (
            codeLikeLines.getOrNull(index + 1) == true ||
                lines.getOrNull(index + 1)?.isBlank() == true && codeLikeLines.getOrNull(index + 2) == true
            )
        if (shouldStartCodeBlock) {
            if (textBuffer.isNotEmpty()) {
                segments.add(Segment.Text(textBuffer.toString()))
                textBuffer.clear()
            }
            inCodeBlock = true
            codeLikeLineCount = 1
            appendLine(codeBuffer, line)
        } else {
            appendLine(textBuffer, line)
        }
    }

    if (inCodeBlock) {
        flushCodeBuffer()
    }
    if (textBuffer.isNotEmpty()) {
        segments.add(Segment.Text(textBuffer.toString()))
    }
    return if (segments.isEmpty()) listOf(Segment.Text(input)) else segments
}

private fun isImplicitCodeLikeLine(line: String): Boolean {
    val trimmed = line.trim()
    if (trimmed.isBlank()) return false
    if (line.startsWith("    ") || line.startsWith("\t")) return true

    val keywordPrefixes = listOf(
        "fun ", "class ", "object ", "interface ",
        "val ", "var ", "override ",
        "import ", "package ",
        "def ", "from ", "return ",
        "if (", "if ", "for ", "while ",
    )
    if (keywordPrefixes.any { trimmed.startsWith(it) }) return true

    if (trimmed == "{" || trimmed == "}" || trimmed.endsWith("{")) return true

    val looksLikeJson = (
        (trimmed.startsWith("{") && trimmed.endsWith("}")) ||
            (trimmed.startsWith("[") && trimmed.endsWith("]")) ||
            (trimmed.startsWith("\"") && trimmed.contains("\":"))
        )
    if (looksLikeJson) return true

    val looksLikeXml = (
        (trimmed.startsWith("<") && trimmed.endsWith(">") && trimmed.contains("</")) ||
            trimmed.startsWith("</")
        )
    return looksLikeXml
}
