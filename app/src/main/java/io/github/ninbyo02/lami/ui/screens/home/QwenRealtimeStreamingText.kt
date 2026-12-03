package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.QwenRealtimePhrasePolicy

/** A null result means that an already spoken cumulative prefix was revised. */
internal fun splitQwenRealtimeStreamingText(
    fullText: String,
    final: Boolean,
    consumedLength: Int,
    expectedPrefix: String?,
    shortPhrases: Boolean = false,
): StreamingTtsTextChunks? {
    val text = fullText.trimStart()
    if (expectedPrefix != null) {
        if (expectedPrefix.length != consumedLength) return null
        if (!text.startsWith(expectedPrefix)) {
            // Completion can trim a final newline after the corresponding speech was queued.
            // No words changed, so finish the open stream instead of cancelling its remaining audio.
            if (text.length < expectedPrefix.length && text.trimEnd() == expectedPrefix.trimEnd()) {
                return StreamingTtsTextChunks(emptyList(), text.length)
            }
            return null
        }
    }
    val consumed = consumedLength.coerceIn(0, text.length)
    val pending = text.substring(consumed)
    val chunks = if (final) {
        QwenRealtimePhrasePolicy.split(pending, shortPhrases = shortPhrases)
    } else {
        QwenRealtimePhrasePolicy.splitChatPartial(pending, opening = consumed == 0, shortPhrases = shortPhrases)
    }
    return StreamingTtsTextChunks(chunks, consumed + chunks.sumOf(String::length))
}
