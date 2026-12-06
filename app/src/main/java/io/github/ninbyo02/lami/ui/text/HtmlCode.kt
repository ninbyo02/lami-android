package io.github.ninbyo02.lami.ui.text

internal fun isHtmlCode(lang: String?, code: String): Boolean {
    if (code.isBlank()) return false
    val language = lang.orEmpty().trim().lowercase().substringBefore(';')
    if (language.isNotEmpty()) {
        return language in setOf("html", "htm", "text/html") ||
            language.endsWith(".html") || language.endsWith(".htm")
    }
    return Regex("^(?:<!doctype\\s+html(?:\\s|>)|<html(?:\\s|>))", RegexOption.IGNORE_CASE)
        .containsMatchIn(code.trimStart().removePrefix("\uFEFF").trimStart())
}

internal fun canDownloadHtml(segment: Segment.Code, isStreaming: Boolean): Boolean =
    !isStreaming && isHtmlCode(segment.lang, segment.code) && (segment.isClosed ||
        (isHtmlCode(null, segment.code) && Regex("</html>\\s*$", RegexOption.IGNORE_CASE).containsMatchIn(segment.code)))
