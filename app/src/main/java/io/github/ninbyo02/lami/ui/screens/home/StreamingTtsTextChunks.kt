package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.LamiContextualPronunciation
import io.github.ninbyo02.lami.tts.LamiPostalPronunciation
import io.github.ninbyo02.lami.tts.SpeechIsoDateTime
import io.github.ninbyo02.lami.tts.SpeechJapaneseDateTime

private const val STREAMING_TTS_TARGET_CHARS = 120
private const val STREAMING_TTS_MIN_WHITESPACE_BREAK_CHARS = 48

internal data class StreamingTtsTextChunks(
    val texts: List<String>,
    val consumedLength: Int,
)

/** Returns unsaid chunks and the consumed offset after normalizing leading whitespace. */
internal fun splitStreamingTtsText(
    fullText: String,
    final: Boolean = false,
    consumedLength: Int = 0,
    confirmedJapaneseSentencesOnly: Boolean = false,
): StreamingTtsTextChunks {
    // Server completion trims the response. Use the same origin during streaming so a
    // removed leading newline cannot move the cursor past the first character of the tail.
    val text = fullText.trimStart()
    val texts = mutableListOf<String>()
    // A trimmed completion can arrive as another streaming update before the final event.
    // Clamp both kinds of update; new responses explicitly reset the cursor in ChatScreen.
    var consumed = consumedLength.coerceIn(0, text.length)
    while (consumed < text.length) {
        val unsaid = text.substring(consumed)
        val breakIndex = if (confirmedJapaneseSentencesOnly) unsaid.indexOfAny(charArrayOf('。', '！', '？'))
            else findStreamingTtsBreakIndex(unsaid)
        if (breakIndex < 0) break
        val end = consumed + breakIndex + 1
        texts += text.substring(consumed, end)
        consumed = end
    }
    if (final && consumed < text.length) {
        texts += text.substring(consumed)
        consumed = text.length
    }
    return StreamingTtsTextChunks(texts, consumed)
}

internal fun findStreamingTtsBreakIndex(remaining: String): Int {
    val sentenceBreakIndex = remaining.indexOfAny(charArrayOf('。', '！', '？', '!', '?', '\n'))
    if (sentenceBreakIndex in 0 until STREAMING_TTS_TARGET_CHARS) return sentenceBreakIndex
    val isoTokens = SpeechIsoDateTime.streamingTokenRanges(remaining) + SpeechJapaneseDateTime.streamingTokenRanges(remaining)
    val clauseBreakIndex = remaining.indices.firstOrNull { index ->
        remaining[index] in "、,，;；:：" && isoTokens.none { index in it } &&
            !(remaining[index] in ",，:：" && remaining.getOrNull(index - 1)?.isDigit() == true &&
                remaining.getOrNull(index + 1)?.isDigit() != false)
    } ?: -1
    if (clauseBreakIndex in 0 until STREAMING_TTS_TARGET_CHARS) return clauseBreakIndex
    if (remaining.length >= STREAMING_TTS_TARGET_CHARS) {
        val addresses = LamiPostalPronunciation.scanIfPrepared(remaining, keepPending = true)
        val contextual = LamiContextualPronunciation.scan(remaining, keepPending = true)
        val pendingStart = listOfNotNull(addresses.pendingStart, contextual.pendingStart).minOrNull()
        // A whitespace boundary helps long prose without cutting words or Japanese phrases.
        for (index in STREAMING_TTS_TARGET_CHARS - 1 downTo STREAMING_TTS_MIN_WHITESPACE_BREAK_CHARS) {
            val end = index + 1
            if (remaining[index].isWhitespace() && addresses.places.none { it.splits(end) } &&
                contextual.readings.none { end > it.context.first && end <= it.context.last } &&
                (pendingStart == null || end <= pendingStart)) return index
        }
    }
    return if (sentenceBreakIndex >= 0) sentenceBreakIndex else clauseBreakIndex
}
