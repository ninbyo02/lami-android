package io.github.ninbyo02.lami.tts

/** The user supplies a reading, never a scope decision. Acoustic proof is still required. */
internal object SpeechQualityReadingScope {
    const val MAX_CONFIRMED_CONTEXTS = 6
    private val katakana = Regex("[ァ-ヶー]{2,24}")
    private val identifier = Regex("[A-Za-z][A-Za-z0-9_.-]*[A-Za-z0-9]")

    fun canGeneralize(word: String, reading: String, rules: List<SpeechQualityRule>): Boolean {
        val expected = SpeechQualityReading.canonical(reading)
        if (expected.isEmpty() || word.length !in 2..24) return false
        if (rules.any { it.active && it.origin == "user" && it.aliases.firstOrNull() == word &&
                SpeechQualityReading.canonical(it.profile.nativeText) != expected }) return false

        // Explicit phonetic spelling and stable model/version identifiers do not need a
        // blanket user assertion that every future sentence has the same reading.
        if (katakana.matches(word) && SpeechQualityReading.canonical(word) == expected) return true
        if (identifier.matches(word) && word.any(Char::isDigit)) return true

        val tokens = JapaneseMorphology.tokenize(word)
        if (tokens.isEmpty() || tokens.any { !it.isKnown || it.partOfSpeechLevel1 != "名詞" ||
                it.partOfSpeechLevel2 in listOf("数", "代名詞", "非自立") }) return false
        // This lexicon excludes ambiguous spellings and proper-name-only entries.
        // Missing evidence is a reason to keep the confirmed context, never to guess globally.
        val unique = LamiUniDicPronunciation.unambiguousReading(word) ?: return false
        return SpeechQualityReading.canonical(unique) == expected
    }
}
