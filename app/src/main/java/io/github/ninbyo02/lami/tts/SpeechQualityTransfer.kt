package io.github.ninbyo02.lami.tts

import androidx.annotation.Keep

@Keep
internal data class SpeechQualityTransfer(
    val word: String, val reading: String, val nativeWord: String, val profile: SpeechQualityProfile,
    val cases: List<String>, val status: String = "pending", val detail: String = "",
    val baseline: List<SpeechQualityUserEvidence> = emptyList(),
    val checked: List<SpeechQualityUserEvidence> = emptyList(),
    val failures: Int = 0,
) {
    val pending: Boolean get() = status == "pending"
    val proofSources: Set<String> get() = cases.map(SpeechQualityTransfers::contextKey).toSet()
}

/** Transfer only a localized, unambiguous lexical error. Validation is separate from serving. */
internal object SpeechQualityTransfers {
    const val REPEATS = 2
    private val punctuation = "。、，,！!？?（）()「」『』【】 \n"

    fun contextKey(source: String): String = speechQualityHash(SpeechQualityReading.reading(source)
        ?: java.text.Normalizer.normalize(source, java.text.Normalizer.Form.NFKC).filterNot { it in punctuation || it.isWhitespace() })

    private fun ranges(text: String, word: String): List<IntRange> =
        LamiUniDicPronunciation.synthesisWordRanges(text).filter { text.substring(it) == word }

    /** No dictionary loading on the speech path. Never replace a substring of another word. */
    fun apply(source: String, baseline: String, transfer: SpeechQualityTransfer): SpeechQualityProfile? {
        if (source.length > 256 || source.any { it in "`<>" } || "://" in source || "www." in source) return null
        if (SpeechQualityReading.reading(source) == null || ranges(source, transfer.word).size != 1) return null
        if (SpeechQualityReading.reading(transfer.word) != transfer.reading) return null
        val literal = ranges(baseline, transfer.word)
        val at: Int; val size: Int
        if (literal.size == 1) {
            at = literal.single().first; size = transfer.word.length
        } else {
            // A kana frontend may remove the written word. Only map an unambiguous single
            // occurrence; a second homophone or a larger compound must not be edited.
            val otherSameReading = LamiUniDicPronunciation.synthesisWordRanges(source).any {
                source.substring(it) != transfer.word && SpeechQualityReading.reading(source.substring(it)) == transfer.reading
            }
            if (otherSameReading || transfer.nativeWord.isBlank()) return null
            val index = baseline.indexOf(transfer.nativeWord)
            if (index < 0 || baseline.indexOf(transfer.nativeWord, index + transfer.nativeWord.length) >= 0) return null
            at = index; size = transfer.nativeWord.length
        }
        val native = baseline.replaceRange(at, at + size, transfer.profile.nativeText)
        if (native.codePointCount(0, native.length) > VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS ||
            SpeechQualityReading.reading(native, strict = false) != SpeechQualityReading.reading(source)) return null
        return SpeechQualityProfile(native, transfer.profile.steps)
    }

    private fun compatible(expected: String, actual: String) = actual in expected.split('/')

    /** Includes both neighbours of an insertion, so a boundary error cannot pick either word. */
    private fun changedPhones(expected: String, actual: String): Set<Int> {
        val left = expected.split(' ').filter(String::isNotBlank)
        val right = actual.split(' ').filter(String::isNotBlank)
        if (left.size > 256 || right.size > 512) return emptySet()
        val costs = Array(left.size + 1) { IntArray(right.size + 1) }
        for (i in left.indices) costs[i + 1][0] = i + 1
        for (j in right.indices) costs[0][j + 1] = j + 1
        for (i in 1..left.size) for (j in 1..right.size) costs[i][j] = minOf(costs[i - 1][j] + 1,
            costs[i][j - 1] + 1, costs[i - 1][j - 1] + if (compatible(left[i - 1], right[j - 1])) 0 else 1)
        val result = mutableSetOf<Int>(); var i = left.size; var j = right.size
        while (i > 0 || j > 0) when {
            i > 0 && j > 0 && compatible(left[i - 1], right[j - 1]) -> { i--; j-- }
            i > 0 && costs[i][j] == costs[i - 1][j] + 1 -> result.add(--i)
            j > 0 && costs[i][j] == costs[i][j - 1] + 1 -> {
                if (i > 0) result += i - 1
                if (i < left.size) result += i
                j--
            }
            else -> { result += --i; j-- }
        }
        return result
    }

    /** Worker-only: names, numbers, ambiguous spellings, compounds without an exact entry defer. */
    fun propose(source: String, candidate: SpeechQualityProfile, before: SpeechQualityPhones?): SpeechQualityTransfer? {
        val expected = SpeechQualityReading.reading(source) ?: return null
        val reference = SpeechQualityPhonemes.expected(expected, SpeechQualityReading.kana(source)) ?: return null
        if (before == null || !before.confidence.isFinite() || !before.weakest.isFinite() ||
            before.confidence < SpeechQualityUserAssessment.MIN_CONFIDENCE ||
            before.weakest < SpeechQualityUserAssessment.MIN_PHONE_CONFIDENCE) return null
        val changed = changedPhones(reference, before.phones)
        if (changed.isEmpty()) return null
        val tokens = JapaneseMorphology.tokenize(source)
        fun phoneCount(text: String): Int = if (text.isBlank()) 0 else
            SpeechQualityPhonemes.expected(SpeechQualityReading.canonical(text))?.split(' ')?.size ?: -1
        val targets = LamiUniDicPronunciation.synthesisWordRanges(source).mapNotNull { range ->
            val word = source.substring(range)
            if (word.length !in 2..24 || word.any(Char::isDigit)) return@mapNotNull null
            val own = tokens.filter { it.position >= range.first && it.position <= range.last }
            if (own.isEmpty() || own.first().partOfSpeechLevel1 != "名詞" ||
                own.any { !it.isKnown || it.partOfSpeechLevel2 in listOf("固有名詞", "数", "代名詞", "非自立") }) return@mapNotNull null
            val reading = SpeechQualityReading.reading(word) ?: return@mapNotNull null
            val lexical = LamiUniDicPronunciation.unambiguousReading(word) ?: return@mapNotNull null
            if (SpeechQualityReading.canonical(lexical) != reading) return@mapNotNull null
            val prefix = tokens.takeWhile { it.position < range.first }.joinToString("") { it.pronunciation.takeUnless { it == "*" } ?: it.surface }
            val first = phoneCount(prefix); val length = phoneCount(own.joinToString("") { it.pronunciation ?: it.surface })
            if (first < 0 || length <= 0 || changed.none { it in first until first + length }) return@mapNotNull null
            word to reading
        }.distinct()
        if (targets.size != 1) return null
        val (word, reading) = targets.single()
        val nativeWord = LamiSupertonicJapaneseText.nativeInput(word).trim { it in punctuation }
        val spelling = when {
            word in candidate.nativeText -> word
            candidate.nativeText.count { it in 'ァ'..'ヶ' } > candidate.nativeText.count { it in 'ぁ'..'ゖ' } -> reading.replace("|", "")
            else -> SpeechQualityReading.hiragana(reading.replace("|", ""))
        }
        val cases = listOf(source, "${word}を確認します。", "${word}について話します。", "${word}の話を聞きます。")
            .distinctBy(::contextKey).take(3)
        val proposal = SpeechQualityTransfer(word, reading, nativeWord, SpeechQualityProfile(spelling, candidate.steps), cases)
        if (proposal.cases.distinct().size != 3 || proposal.cases.any {
                it.length > 80 || apply(it, LamiSupertonicJapaneseText.nativeInput(it), proposal) == null }) return null
        return proposal
    }

    fun reference(source: String): String? {
        val expected = SpeechQualityReading.reading(source) ?: return null
        return SpeechQualityPhonemes.expected(expected, SpeechQualityReading.kana(source))
    }

    fun valid(transfer: SpeechQualityTransfer): Boolean = runCatching {
        transfer.word.length in 2..24 && transfer.reading.length in 1..128 && transfer.nativeWord.length in 1..80 &&
            SpeechQualityReading.reading(transfer.word) == transfer.reading &&
            transfer.profile.steps in listOf(5, 7) && transfer.profile.cpu &&
            transfer.profile.actualSpeed == 1f && transfer.profile.actualSeed == 42 &&
            SpeechQualityReading.reading(transfer.profile.nativeText, strict = false) == transfer.reading &&
            transfer.cases.size == 3 && transfer.proofSources.size == 3 && transfer.cases.all {
                it.length <= 80 && reference(it) != null && apply(it, LamiSupertonicJapaneseText.nativeInput(it), transfer) != null } &&
            transfer.status in listOf("pending", "verified", "deferred") && transfer.detail.length <= 240 &&
            transfer.failures >= 0 &&
            transfer.baseline.size <= 6 && transfer.checked.size <= 6 &&
            (transfer.status != "pending" || transfer.checked.size < 6) &&
            transfer.baseline.size in transfer.checked.size..transfer.checked.size + 1 &&
            (transfer.baseline + transfer.checked).all { it.caseIndex in 0..2 && it.round in 0..1 &&
                it.transcript.length <= 512 && it.expectedPhones.length <= 1024 && it.issues.size <= 16 &&
                (it.phones == null || it.phones.phones.length <= 2048) } &&
            (transfer.status != "verified" || complete(transfer))
    }.getOrDefault(false)

    fun complete(transfer: SpeechQualityTransfer): Boolean {
        if (transfer.cases.size != 3 || transfer.proofSources.size != 3 || transfer.baseline.size != 6 || transfer.checked.size != 6) return false
        return transfer.checked.indices.all { i ->
            val row = transfer.checked[i]; val before = transfer.baseline[i]
            val case = i % 3; val round = i / 3
            val expected = SpeechQualityReading.reading(transfer.cases[case]) ?: return false
            val reference = reference(transfer.cases[case]) ?: return false
            if (row.caseIndex != case || row.round != round || before.caseIndex != case || before.round != round ||
                row.expectedPhones != reference || before.expectedPhones != reference || row.transcriptReading != expected ||
                row.phones == null || row.phones.confidence < SpeechQualityUserAssessment.MIN_CONFIDENCE ||
                row.phones.weakest < SpeechQualityUserAssessment.MIN_PHONE_CONFIDENCE || before.wave.pitch <= 0 ||
                !before.wave.pitch.isFinite() || before.wave.clipped != 0 || !before.wave.rms.isFinite() || before.wave.rms <= .001f) return false
            val inspected = SpeechQualityUserAssessment.inspect(case, round, expected, row.transcript, row.transcriptReading,
                row.phones, SpeechQualityAuditor.Render(floatArrayOf(), row.wave, row.synthesisMillis, row.firstAudioMillis), before, reference)
            row.passed && inspected.passed && (round == 0 || SpeechQualityUserAssessment.stable(transfer.checked[case], row))
        }
    }
}
