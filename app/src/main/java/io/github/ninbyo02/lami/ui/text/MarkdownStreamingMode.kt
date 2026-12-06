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
    if (!text.contains("\\n")) return text
    var fenceMarker: Char? = null
    var fenceLength = 0
    return text.split('\n').joinToString("\n") { line ->
        val trimmed = line.trimStart()
        val marker = trimmed.firstOrNull()?.takeIf { it == '`' || it == '~' }
        val length = if (marker == null) 0 else trimmed.takeWhile { it == marker }.length
        if (length >= 3 && fenceMarker == null) {
            fenceMarker = marker
            fenceLength = length
            line
        } else if (fenceMarker != null && marker == fenceMarker && length >= fenceLength && trimmed.drop(length).isBlank()) {
            fenceMarker = null
            line
        } else if (fenceMarker != null) {
            // In JavaScript/Python/regular expressions, \\n is source, not a display escape.
            line
        } else {
            line.replace("\\n", "\n")
        }
    }
}
