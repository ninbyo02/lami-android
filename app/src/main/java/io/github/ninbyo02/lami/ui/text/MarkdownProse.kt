package io.github.ninbyo02.lami.ui.text

internal val markdownQuoteLine = Regex("""(?m)^ {0,3}>[^\r\n]*""")
private val markdownLiteralLines = Regex("""(?m)^(?:[ \t]*>| {4}|\t)[^\r\n]*""")
private val markdownInlineTokens = Regex("""`+|!?\[[^\]\r\n]*\]\([^\r\n)]*\)""")

/** Applies text repairs only between code, quotations, and inline Markdown literals. */
internal fun mapMarkdownProse(text: String, transform: (String) -> String): String =
    mapMarkdownParts(text, transform, { it }, includeUnclosedFences = true)

/** Preserves source indices for role marker checks that report positions in the raw output. */
internal fun maskMarkdownLiterals(text: String): String =
    mapMarkdownParts(text, { it }, ::maskNonLineBreaks, includeUnclosedFences = false)

private fun mapMarkdownParts(
    text: String,
    transformProse: (String) -> String,
    transformLiteral: (String) -> String,
    includeUnclosedFences: Boolean,
): String {
    if (isHtmlCode(lang = null, code = text)) return transformLiteral(text)
    return buildString(text.length) {
        var cursor = 0
        for (fence in fencedMarkdownCodeRanges(text)) {
            if (!fence.isClosed && !includeUnclosedFences) break
            appendProseBetweenBlocks(text.substring(cursor, fence.start), transformProse, transformLiteral)
            append(transformLiteral(text.substring(fence.start, fence.endExclusive)))
            cursor = fence.endExclusive
        }
        appendProseBetweenBlocks(text.substring(cursor), transformProse, transformLiteral)
    }
}

private fun StringBuilder.appendProseBetweenBlocks(
    text: String,
    transformProse: (String) -> String,
    transformLiteral: (String) -> String,
) {
    var cursor = 0
    for (line in markdownLiteralLines.findAll(text)) {
        appendProseBetweenInlineLiterals(text.substring(cursor, line.range.first), transformProse, transformLiteral)
        append(transformLiteral(line.value))
        cursor = line.range.last + 1
    }
    appendProseBetweenInlineLiterals(text.substring(cursor), transformProse, transformLiteral)
}

private fun StringBuilder.appendProseBetweenInlineLiterals(
    text: String,
    transformProse: (String) -> String,
    transformLiteral: (String) -> String,
) {
    val tokens = markdownInlineTokens.findAll(text).toList()
    var cursor = 0
    var index = 0
    while (index < tokens.size) {
        val token = tokens[index++]
        val start = token.range.first
        var end = token.range.last + 1
        if (token.value.startsWith('`')) {
            if (isEscapedMarkdownDelimiter(text, start)) continue
            val closing = (index until tokens.size).firstOrNull { tokens[it].value == token.value } ?: continue
            end = tokens[closing].range.last + 1
            index = closing + 1
        }
        append(transformProse(text.substring(cursor, start)))
        append(transformLiteral(text.substring(start, end)))
        cursor = end
    }
    append(transformProse(text.substring(cursor)))
}

private fun maskNonLineBreaks(text: String): String =
    buildString(text.length) {
        for (character in text) append(if (character == '\n' || character == '\r') character else ' ')
    }

private fun isEscapedMarkdownDelimiter(text: String, index: Int): Boolean {
    var start = index
    while (start > 0 && text[start - 1] == '\\') start--
    return (index - start) % 2 != 0
}
