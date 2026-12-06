package io.github.ninbyo02.lami.tts

/** Native duration control and bounded attenuation; the accepted speaker data stays fixed. */
internal data class SupertonicPhraseProsody(val speed: Float, val gain: Float, val denoiseSteps: Int? = null) {
    init {
        require(speed in 0.97f..1.05f && gain in 0.92f..1f)
        require(denoiseSteps == null || denoiseSteps in 5..10)
    }

    fun applyGain(samples: FloatArray): FloatArray {
        if (gain != 1f) for (index in samples.indices) samples[index] *= gain
        return samples
    }
}

internal object LamiSupertonicProsody {
    private val label = SupertonicPhraseProsody(1f, 1f)
    private val clearReading = SupertonicPhraseProsody(1f, 1f, denoiseSteps = 7)
    private val qualityReadings = setOf("れきし", "レキシ", "科学", "かがく", "カガク",
        "ヨーヤク", "ようやく", "ヨウヤク", "よーやく", "メール", "めえる", "めーる", "ユウうつ")
    private const val SHORT_QUALITY_CODE_POINTS = 18
    private const val BRACKETS = "（()）「」『』【】［］[]"
    private val spokenMeters = Regex("(?:ぜろ|いち|に|さん|よん|ご|ろく|なな|はち|きゅう|じゅう|ひゃく|びゃく|ぴゃく|せん|ぜん|まん|おく)メートル")

    /** Keep one delivery throughout a reply, including labels and CPU warm-cache entries. */
    fun forText(text: String, enabled: Boolean = true): SupertonicPhraseProsody {
        if (!enabled || text.isBlank() || ChatReplyPacing.isComma(text) || ChatReplyPacing.isExampleLabel(text)) return label
        // This compound's kana reading corrects rushed syllables; seven steps
        // preserve its voiced /d/ on both model routes at the common speed/gain.
        if (LamiSupertonicJapaneseText.hasIdeaDraftingReading(text)) return clearReading
        // The native kanji blurred /byo:/ into /ryo:/; its compared kana needs
        // seven steps in labels and sentences, at the common speed and gain.
        if (LamiSupertonicJapaneseText.hasDepictionReading(text)) return clearReading
        // Japanese names and alphabet readings retain their syllables at seven
        // steps on the learned LAMI voice, including the NPU-selected route.
        if (LamiSupertonicJapaneseText.hasAppointmentReading(text) || LamiJapaneseLoanwords.hasReading(text)) return clearReading
        // Keep the clock's number/counter boundaries clear at the common pace.
        if (SpeechJapaneseDateTime.hasClockReading(text) || SpeechJapaneseDateTime.hasCalendarReading(text)) return clearReading
        // Five steps repeated a consonant in にせんメートル; seven retained
        // both the explicit quantity and the complete unit at the common speed.
        if (spokenMeters.containsMatchIn(text)) return clearReading
        // Five steps weakened the final /ba/ after もし on the accepted voice.
        if ("もしよろしければ" in text) return clearReading
        val phrase = text.trim { it.isWhitespace() || it in BRACKETS }
        val core = phrase.trimEnd('。', '.', '！', '!', '？', '?')
        if (core in qualityReadings) return clearReading
        if (LamiSupertonicJapaneseText.isComparedReadingLabel(text)) return label
        val short = phrase.codePointCount(0, phrase.length) <= SHORT_QUALITY_CODE_POINTS
        // Five steps blurred the consecutive vowels or voiced the final /ts/
        // in connected speech. Preserve the compared quality setting while
        // keeping speed and gain identical to every other spoken phrase.
        if ("ユウうつ" in phrase) return clearReading
        // Questions and long clauses retain the fast route. Punctuation and
        // transition words no longer select a brighter or gentler delivery.
        if (short && core.endsWith("ます") && !phrase.endsWith('?') && !phrase.endsWith('？')) return clearReading
        return label
    }
}
