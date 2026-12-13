package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.SpeechTextBuilder

private val protectedAssistantCode = Regex(
    "```[\\s\\S]*?(?:```|\\z)|~~~[\\s\\S]*?(?:~~~|\\z)|`[^`\\r\\n]*(?:`|\\z)",
)

internal fun normalizeAssistantCounterNumbers(text: String): String {
    var updated: StringBuilder? = null
    var cursor = 0
    var copiedUntil = 0

    fun normalizeProse(end: Int) {
        val prose = text.substring(cursor, end)
        val normalized = SpeechTextBuilder.normalizeCounterNumbers(prose)
        if (normalized == prose) return
        val output = updated ?: StringBuilder().also { updated = it }
        output.append(text, copiedUntil, cursor).append(normalized)
        copiedUntil = end
    }

    // Keep code examples intact, including incomplete fences during streaming.
    for (code in protectedAssistantCode.findAll(text)) {
        normalizeProse(code.range.first)
        cursor = code.range.last + 1
    }
    normalizeProse(text.length)
    return updated?.append(text, copiedUntil, text.length)?.toString() ?: text
}
