package io.github.ninbyo02.lami.ui.text

enum class MarkdownStreamingMode(
    val storageValue: String,
    val displayLabel: String,
) {
    LAMI_RECOVERY_V1(
        storageValue = "lami_recovery_v1",
        displayLabel = "Lami Recovery v1",
    ),
    EDGE_GALLERY_COMPAT(
        storageValue = "edge_gallery_compat",
        displayLabel = "Edge Gallery compatible",
    );

    companion object {
        val DEFAULT: MarkdownStreamingMode = LAMI_RECOVERY_V1

        fun fromStorage(raw: String?): MarkdownStreamingMode {
            return entries.firstOrNull { mode ->
                mode.storageValue == raw || mode.name == raw
            } ?: DEFAULT
        }
    }
}

fun resolveEffectiveMarkdownStreamingMode(
    storedMode: MarkdownStreamingMode,
    isDebugBuild: Boolean,
): MarkdownStreamingMode {
    return if (isDebugBuild) storedMode else MarkdownStreamingMode.DEFAULT
}

fun processEdgeGalleryCompatibleMarkdown(text: String): String {
    if (!text.contains("\\n") || isHtmlCode(lang = null, code = text)) return text
    return buildString(text.length) {
        var cursor = 0
        for (fence in fencedMarkdownCodeRanges(text)) {
            appendWithEscapedProseNewlines(text.substring(cursor, fence.start))
            append(text, fence.start, fence.endExclusive)
            cursor = fence.endExclusive
        }
        appendWithEscapedProseNewlines(text.substring(cursor))
    }
}

internal fun MarkdownStreamingMode.previewOllamaMarkdown(text: String): String = when (this) {
    MarkdownStreamingMode.LAMI_RECOVERY_V1 -> {
        val lastFence = fencedMarkdownCodeRanges(text).lastOrNull()
        if (lastFence == null || lastFence.isClosed) {
            text
        } else {
            val prefix = text.substring(0, lastFence.start)
            prefix + "コード生成中…"
        }
    }
    MarkdownStreamingMode.EDGE_GALLERY_COMPAT -> processEdgeGalleryCompatibleMarkdown(text)
}

private val inlineOrIndentedCode = Regex("""(?m)^(?: {4}|\t)[^\r\n]*|`+""")

private fun StringBuilder.appendWithEscapedProseNewlines(text: String) {
    var cursor = 0
    var inlineMarkerLength = 0
    for (marker in inlineOrIndentedCode.findAll(text)) {
        val start = marker.range.first
        val end = marker.range.last + 1
        val backticks = marker.value.startsWith('`')
        if (inlineMarkerLength > 0) {
            if (backticks && marker.value.length == inlineMarkerLength) {
                append(text, cursor, end)
                cursor = end
                inlineMarkerLength = 0
            }
        } else {
            append(text.substring(cursor, start).replace("\\n", "\n"))
            if (backticks) {
                cursor = start
                inlineMarkerLength = marker.value.length
            } else {
                append(text, start, end)
                cursor = end
            }
        }
    }
    if (inlineMarkerLength > 0) append(text, cursor, text.length)
    else append(text.substring(cursor).replace("\\n", "\n"))
}
