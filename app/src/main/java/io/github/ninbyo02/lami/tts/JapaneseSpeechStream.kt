package io.github.ninbyo02.lami.tts

/** Runs on the TTS worker. Transport fragments are not necessarily complete Japanese words. */
internal class JapaneseSpeechStream {
    private var pending = ""
    private val learned = SpeechQualityCapture.current()?.snapshot ?: SpeechQualityRuntime.currentSnapshot

    fun append(text: String, final: Boolean = false): List<String> {
        val joined = pending + text
        pending = ""
        if (joined.isEmpty()) return emptyList()
        val dateStart = SpeechJapaneseDateTime.pendingStart(joined)
        if (final || joined.last().isWhitespace() || joined.last() in "。.!！?？、，,;；（()）「」『』【】［］[]" ||
            joined.last() in ":：" && dateStart == null) return listOf(joined)
        var start = listOfNotNull(dateStart, LamiUniDicPronunciation.pendingStreamWordStart(joined), learned.pendingStart(joined))
            .minOrNull() ?: return listOf(joined)
        // Numeric dates have already expanded to kana on this worker. Morphology can
        // retain only ゅうにじ while releasing にじ from the same 22時. Retain the
        // whole spoken counter (and month/day pair), including overlapping ranges.
        val counters = SpeechJapaneseDateTime.spokenTokenRanges(joined)
        while (true) {
            val whole = counters.filter { start > it.first && start <= it.last }.minOfOrNull { it.first } ?: break
            start = whole
        }
        pending = joined.substring(start)
        val ready = joined.substring(0, start)
        return if (ready.isEmpty()) emptyList() else listOf(ready)
    }

    fun finish(): List<String> = pending.takeIf(String::isNotEmpty)?.let { listOf(it) }.orEmpty().also { pending = "" }
}
