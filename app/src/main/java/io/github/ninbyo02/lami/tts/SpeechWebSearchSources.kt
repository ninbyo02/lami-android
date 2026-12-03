package io.github.ninbyo02.lami.tts

/** App-owned citation block. Keep its links on screen and out of speech and subsequent model history. */
internal const val WEB_SEARCH_SOURCE_DELIMITER = "\n\n---\n\n**ウェブ検索の出典（DuckDuckGo）**\n"

internal fun withoutWebSearchSources(text: String): String {
    val complete = text.indexOf(WEB_SEARCH_SOURCE_DELIMITER)
    if (complete >= 0) return text.substring(0, complete)
    // Some output paths reveal finalized Markdown in pieces. Hold a pending app citation heading too.
    for (length in minOf(text.length, WEB_SEARCH_SOURCE_DELIMITER.length - 1) downTo 5) {
        if (text.endsWith(WEB_SEARCH_SOURCE_DELIMITER.take(length))) return text.dropLast(length)
    }
    return text
}

internal fun historyTextWithoutWebSearchSources(text: String, isUserMessage: Boolean): String =
    if (isUserMessage) text else withoutWebSearchSources(text)
