package io.github.ninbyo02.lami.ui.text

private val htmlArtifactHeading = Regex(
    """(ダウンロード用HTML（PCの保存ファイル）|(?:保存済み|修正前)のHTML（今回の修正は未完了）)\s*[:：]\s*`?([^`]+\.html?)`?""",
    RegexOption.IGNORE_CASE,
)

internal fun isPcHtmlAttachment(text: String): Boolean {
    val lines = text.lineSequence().filter(String::isNotBlank).take(2).toList()
    if (lines.size != 2 || !htmlArtifactHeading.matches(lines[0].trim())) return false
    val openingFence = lines[1].trim()
    return openingFence.startsWith("```") && openingFence.trimStart('`') == "html"
}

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

internal fun prepareHtmlAttachments(segments: List<Segment>): List<Segment> {
    val result = segments.toMutableList()
    for (index in 1 until segments.size) {
        val code = segments[index] as? Segment.Code ?: continue
        val prose = segments[index - 1] as? Segment.Text ?: continue
        if (!canDownloadHtml(code, isStreaming = false)) continue

        val lines = prose.text.trimEnd().lines()
        val heading = htmlArtifactHeading.matchEntire(lines.last().trim()) ?: continue
        val headingContents = heading.groupValues.drop(1)
        val path = heading.groupValues[2]
        val fileName = path.substringAfterLast('/').substringAfterLast('\\')
        if (fileName.substringBeforeLast('.').isNotBlank() && fileName.none(Char::isISOControl)) {
            result[index] = code.copy(htmlFileName = fileName, pcHtmlPath = path)
        }

        var firstHeading = lines.lastIndex
        for (lineIndex in lines.lastIndex - 1 downTo 0) {
            val line = lines[lineIndex].trim()
            if (line.isEmpty()) continue
            if (htmlArtifactHeading.matchEntire(line)?.groupValues?.drop(1) != headingContents) break
            firstHeading = lineIndex
        }
        if (firstHeading < lines.lastIndex) {
            result[index - 1] = Segment.Text((lines.take(firstHeading) + lines.last()).joinToString("\n"))
        }
    }
    return result
}
