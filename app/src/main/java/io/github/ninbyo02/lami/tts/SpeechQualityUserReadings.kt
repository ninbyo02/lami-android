package io.github.ninbyo02.lami.tts

import androidx.annotation.Keep
import java.text.Normalizer
import java.util.Locale

@Keep
internal data class SpeechQualityUserCase(val label: String, val source: String, val prefix: String, val suffix: String,
    val expectedMorae: String? = null) {
    fun input(profile: SpeechQualityProfile): String = prefix + profile.nativeText + suffix
    fun expected(reading: String): String = expectedMorae ?: SpeechQualityReading.canonical(prefix + reading + suffix)
    fun phoneReference(reading: String): String? {
        fun kana(part: String): String? = if (part.none { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }) part
            else SpeechQualityReading.kana(part) ?: SpeechQualityReading.reading(part, strict = false)?.replace("|", "")
        val original = listOfNotNull(kana(prefix), reading, kana(suffix)).joinToString("")
        return SpeechQualityPhonemes.expected(expected(reading), original)
    }
}

@Keep
internal data class SpeechQualityUserCheck(
    val ruleId: String, val signature: String, val word: String, val reading: String,
    val cases: List<SpeechQualityUserCase>, val status: String = "pending", val detail: String = "",
    val checkedAt: Long = 0,
    val progress: SpeechQualityUserProgress? = null,
) {
    val pending: Boolean get() = status == "pending" || status == "checking"
    val statusLabel: String get() = when (status) {
        "verified" -> "確認済み"
        "improved" -> "調整済み"
        "deferred" -> "判定保留"
        "checking" -> "検査中"
        else -> if ((progress?.rendered ?: 0) > 0) "再検査待ち" else "未検査"
    }
}

/** Derives disposable inspection targets from the authoritative manual dictionary. */
internal object SpeechQualityUserReadings {
    private const val REVISION = 3
    const val REPEATS = 2
    const val MAX_CANDIDATES = 36
    private val kanaOnly = Regex("[ぁ-ゖァ-ヶー]+")
    private val englishTerm = Regex("[a-z]+(?:[ -][a-z]+)*")
    private val englishSuggestions = mapOf(
        "nature remo" to listOf("ねいちゃーりも"),
        "github" to listOf("ぎっとはぶ"),
        "firefox" to listOf("ふぁいあふぉっくす", "ふぁいやーふぉっくす"),
        "software" to listOf("そふとうぇあ"), "download" to listOf("だうんろーど"),
        "voiceover" to listOf("ぼいすおーばー"),
        "nas" to listOf("なす"), "ram" to listOf("らむ"), "rom" to listOf("ろむ"),
        "nasa" to listOf("なさ"), "jpeg" to listOf("じぇいぺぐ"), "pin" to listOf("ぴん"),
        "png" to listOf("ぴんぐ", "ぴーえぬじー"),
    )

    fun suggestions(word: String): List<String> {
        if (word.length !in 1..24) return emptyList()
        val term = Normalizer.normalize(word, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        if (!englishTerm.matches(term)) return emptyList()
        englishSuggestions[term]?.let { return it }
        val reading = JapaneseCodeSpeechText.knownWordReading(term) ?: LamiJapaneseLoanwords.render(term)
        val kana = SpeechQualityReading.hiragana(reading.replace(" ", ""))
        return if (kanaOnly.matches(kana)) listOf(kana) else emptyList()
    }

    fun validTuning(reading: String, tuning: SpeechQualityProfile): Boolean =
        tuning.cpu && tuning.steps in listOf(5, 7, 9) && tuning.actualSpeed in .97f..1.03f &&
            tuning.actualSeed in listOf(42, 17, 73) && tuning.nativeText.length in 1..64 &&
            kanaOnly.matches(tuning.nativeText) &&
            SpeechQualityReading.canonical(reading).isNotEmpty() &&
            SpeechQualityReading.canonical(tuning.nativeText) == SpeechQualityReading.canonical(reading)

    fun profile(rule: SpeechQualityRule): SpeechQualityProfile =
        rule.tuning?.takeIf { validTuning(rule.profile.nativeText, it) } ?: rule.profile

    fun plans(state: SpeechQualityState): List<SpeechQualityUserCheck> {
        val rules = state.rules.filter { it.active && it.origin == "user" && it.fingerprint == state.fingerprint }
            .sortedByDescending { it.createdAt }
        // Tuning is assessed against the saved reading, independently of prior adjustments.
        val snapshot = SpeechQualitySnapshot(state.fingerprint, rules.map { it.copy(tuning = null) }, forValidation = true)
        return rules.map { rule ->
            val word = rule.aliases.firstOrNull() ?: rule.source
            val subject = word.endsWith("が") && JapaneseMorphology.tokenize(word).lastOrNull()?.partOfSpeechLevel1 == "助詞"
            val templates = if (subject) listOf(Triple("単語", "", ""), Triple("例文1", "", "うごきます。"),
                Triple("例文2", "", "たいおうします。"), Triple("前後付き", "また", "たいおうします。"))
                else listOf(Triple("単語", "", ""), Triple("例文1", "", "です。"),
                Triple("例文2", "", "についておはなしします。"),
                if (word.lastOrNull() in listOf('が', 'を', 'は', 'に', 'へ', 'と', 'で', 'も'))
                    Triple("前後付き", "「", "」といいます。") else Triple("助詞付き", "", "がきになります。"))
            val cases = if (rule.scopeSources != null || SpeechQualityReading.canonical(rule.profile.nativeText).isEmpty()) emptyList() else templates.mapNotNull { (label, prefix, suffix) ->
                // Preserve the existing standalone scope of numeric/one-character corrections.
                if (label != "単語" && SpeechQualityWordBoundary.standalone(word, rule.reviewConfirmed)) return@mapNotNull null
                val text = prefix + word + suffix
                val pieces = LamiSupertonicJapaneseText.split(SpeechTextBuilder.build(text))
                    .filter { it.isNotBlank() && !ChatReplyPacing.isComma(it) }
                val source = pieces.singleOrNull() ?: return@mapNotNull null
                val native = LamiSupertonicJapaneseText.nativeInput(source)
                val decision = snapshot.decision(source, native) ?: return@mapNotNull null
                val case = SpeechQualityUserCase(label, source, prefix, suffix)
                val expectedInput = case.input(rule.profile)
                if (decision.ids.toSet() != setOf(rule.id) || decision.nativeText != expectedInput ||
                    expectedInput.codePointCount(0, expectedInput.length) > VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS)
                    return@mapNotNull null
                case
            }
            val observed = if (rule.scopeSources != null || !SpeechQualityWordBoundary.standalone(word, rule.reviewConfirmed)) {
                val previous = state.userChecks.firstOrNull { it.ruleId == rule.id && it.reading == rule.profile.nativeText }
                    ?.cases.orEmpty().filter { it.label.startsWith("実際の発話") }.mapNotNull { observedCase(it.source, rule, snapshot) }
                val recordings = (state.tasks + state.evidence.map { it.task }).filter { it.confirmed && it.captureId != null &&
                    it.evidenceFingerprint == state.fingerprint && it.source.contains(word) }.sortedByDescending { it.createdAt }
                    .mapNotNull { recorded -> observedCase(recorded.source, rule, snapshot) }
                val selected = if (rule.scopeSources != null) rule.scopeSources.mapNotNull { observedCase(it, rule, snapshot) }
                    .takeIf { it.size == rule.scopeSources.size }.orEmpty()
                else (previous + recordings).distinctBy { it.source }.take(2)
                selected.mapIndexed { index, case -> case.copy(label = "実際の発話${index + 1}") }
            } else emptyList()
            val allCases = cases + observed
            val signature = speechQualityHash(listOf(REVISION, state.fingerprint, rule.id, word, rule.profile.nativeText,
                rule.profile.steps, allCases).joinToString("\u0000"))
            SpeechQualityUserCheck(rule.id, signature, word, rule.profile.nativeText, allCases,
                status = if (allCases.isEmpty()) "deferred" else "pending",
                detail = if (allCases.isEmpty()) "保存した読みを現在の発話処理へ適用できないため、確認が必要です。" else "")
        }
    }

    private fun observedCase(source: String, rule: SpeechQualityRule, snapshot: SpeechQualitySnapshot): SpeechQualityUserCase? {
        val pieces = LamiSupertonicJapaneseText.split(SpeechTextBuilder.build(source)).filter { it.isNotBlank() && !ChatReplyPacing.isComma(it) }
        if (pieces.size != 1) return null
        val text = pieces.single()
        val native = LamiSupertonicJapaneseText.nativeInput(text)
        val decision = snapshot.decision(text, native) ?: return null
        if (rule.id !in decision.ids || decision.nativeText.length > 80) return null
        val reading = rule.profile.nativeText; val at = decision.nativeText.indexOf(reading)
        if (at < 0 || decision.nativeText.indexOf(reading, at + reading.length) >= 0) return null
        val prefix = decision.nativeText.substring(0, at); val suffix = decision.nativeText.substring(at + reading.length)
        fun part(text: String): String? = if (text.none { it in 'ぁ'..'ゖ' || it in 'ァ'..'ヶ' || Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }) ""
            else SpeechQualityReading.reading(text, strict = false)
        val expected = listOf(part(prefix) ?: return null, SpeechQualityReading.canonical(reading), part(suffix) ?: return null)
            .filter(String::isNotEmpty).joinToString("|")
        if (SpeechQualityPhonemes.expected(expected) == null) return null
        return SpeechQualityUserCase("実際の発話", text, prefix, suffix, expected)
    }

    /** All candidates keep the supplied morae. No dictionary-inferred alternate reading is used. */
    fun candidates(rule: SpeechQualityRule, issues: Set<String> = emptySet()): List<SpeechQualityProfile> {
        val reading = rule.profile.nativeText
        val hira = SpeechQualityReading.hiragana(reading)
        val kata = hira.map { if (it in 'ぁ'..'ゖ') (it.code + 0x60).toChar() else it }.joinToString("")
        val canonical = SpeechQualityReading.canonical(reading).replace("|", "")
        val long = buildString {
            var vowel: String? = null
            for (mora in SpeechQualityReading.canonical(reading).split('|')) {
                if (mora in listOf("ア", "イ", "ウ", "エ", "オ") && mora == vowel && lastOrNull() != 'ー') append('ー')
                else append(mora)
                vowel = SpeechQualityPhonemes.expected(mora)?.substringAfterLast(' ')?.let {
                    mapOf("a" to "ア", "i" to "イ", "u" to "ウ", "e" to "エ", "o" to "オ")[it]
                }
            }
        }
        val native = rule.baselineNative.trim { it.isWhitespace() || it in "。.!！?？「」『』（）()" }
        val forms = listOf(reading, hira, kata, native, canonical, SpeechQualityReading.hiragana(canonical),
            long, SpeechQualityReading.hiragana(long)).distinct().filter { validTuning(reading, SpeechQualityProfile(it, 7)) }
        val base = forms.flatMap { text -> listOf(7, 5, 9).map { SpeechQualityProfile(text, it) } }
        val varied = listOf(17, 73).flatMap { seed -> forms.take(3).flatMap { text ->
            listOf(7, 5, 9).map { SpeechQualityProfile(text, it, seed = seed) } } }
        val speeds = (if ("fast" in issues) listOf(.97f, 1.03f) else listOf(1.03f, .97f)).flatMap { speed ->
            forms.take(3).flatMap { text -> listOf(7, 5).map { SpeechQualityProfile(text, it, speed = speed) } } }
        val ordered = when {
            "fast" in issues || "slow" in issues -> speeds + base + varied
            "pitch_jump" in issues || "pitch" in issues -> varied + base + speeds
            else -> base + varied + speeds
        }
        val word = rule.aliases.firstOrNull() ?: rule.source
        val english = Normalizer.normalize(word, Normalizer.Form.NFKC).any { it in 'A'..'Z' || it in 'a'..'z' }
        val englishProfiles = if (english) listOf(kata, hira).flatMap { text ->
            listOf(5, 7).map { SpeechQualityProfile(text, it) }
        } else emptyList()
        return (englishProfiles + ordered).filter { validTuning(reading, it) && it.key != profile(rule).key }
            .distinctBy { it.key }.take(MAX_CANDIDATES)
    }
}
