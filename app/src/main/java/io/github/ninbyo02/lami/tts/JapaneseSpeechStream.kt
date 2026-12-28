package io.github.ninbyo02.lami.tts

/** Runs on the TTS worker. Transport fragments are not necessarily complete Japanese words. */
internal class JapaneseSpeechStream(private val protectMorphology: Boolean = true) {
    private var pending = ""
    private val learned = SpeechQualityCapture.current()?.snapshot ?: SpeechQualityRuntime.currentSnapshot

    fun append(text: String, final: Boolean = false): List<String> {
        val joined = pending + text
        if (joined.isEmpty()) return emptyList()
        val dateStart = if (protectMorphology) SpeechJapaneseDateTime.pendingStart(joined) else null
        val quantityStart = if (protectMorphology) LamiSupertonicJapaneseText.pendingQuantityStart(joined) else null
        val nameStart = LamiPostalPronunciation.pendingNameCueStart(joined)
        if (final || quantityStart == null && nameStart == null && (joined.last() in "\r\n。.!！?？、，,;；（()）「」『』【】［］[]" ||
            joined.last() in ":：" && dateStart == null)) return release(joined)
        val placeNames = LamiPostalPronunciation.scanIfPrepared(joined, keepPending = true)
        val contextual = LamiContextualPronunciation.scan(joined, keepPending = true)
        val learnedStart = if (protectMorphology) learned.pendingStart(joined) else null
        if (joined.last().isWhitespace() && quantityStart == null && placeNames.pendingStart == null && nameStart == null &&
            contextual.pendingStart == null && learnedStart == null)
            return release(joined)
        val wordStart = if (protectMorphology) LamiUniDicPronunciation.pendingStreamWordStart(joined) else null
        var start = listOfNotNull(dateStart, quantityStart, wordStart, learnedStart, nameStart, placeNames.pendingStart, contextual.pendingStart).minOrNull()
            ?: return release(joined)
        // Numeric dates have already expanded to kana on this worker. Morphology can
        // retain only ゅうにじ while releasing にじ from the same 22時. Retain the
        // whole spoken counter (and month/day pair), including overlapping ranges.
        val quantities = if (protectMorphology) LamiSupertonicJapaneseText.quantityRanges(joined) else emptyList()
        val protected = SpeechJapaneseDateTime.spokenTokenRanges(joined) + quantities +
            placeNames.places.map { it.start until it.end } + contextual.readings.map { it.context }
        while (true) {
            val whole = protected.filter { start > it.first && start <= it.last }.minOfOrNull { it.first } ?: break
            start = whole
        }
        pending = joined.substring(start)
        val ready = joined.substring(0, start)
        return if (ready.isEmpty()) emptyList() else listOf(ready)
    }

    private fun release(text: String): List<String> {
        pending = ""
        return listOf(text)
    }

    fun finish(): List<String> = pending.takeIf(String::isNotEmpty)?.let { listOf(it) }.orEmpty().also { pending = "" }
}
