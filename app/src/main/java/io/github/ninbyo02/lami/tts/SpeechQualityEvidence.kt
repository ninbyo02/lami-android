package io.github.ninbyo02.lami.tts

import androidx.annotation.Keep
import io.github.ninbyo02.lami.BuildConfig

/** A completed recording's identity and original assessment are never rewritten by a recheck. */
@Keep
internal data class SpeechQualityEvidence(
    val id: String, val task: SpeechQualityTask, val reason: String, val assessedAt: Long,
    val evaluationKey: String, val outcome: String = "uncertain", val rechecks: Int = 0,
    val assessmentKind: String = "recorded_pcm", val evaluatedFingerprint: String? = null,
    val evaluatedProfile: SpeechQualityProfile? = null,
)

internal data class SpeechQualityReview(
    val id: String, val word: String, val source: String, val scopeSource: String,
    val readings: List<String>, val occurrences: Int, val evidenceId: String,
)

internal object SpeechQualityEvidencePolicy {
    const val MAX_ITEMS = 256
    const val MAX_PER_SOURCE = 3
    const val SNOOZE_MS = 7L * 24 * 60 * 60 * 1000
    val reasons = setOf("expected_unknown", "transcript_unknown", "phone_uncertain", "phone_unsupported",
        "recognizer_disagreement", "candidate_exhausted", "old_generation", "audio_error", "manual_uncertain")

    data class Reference(val kana: String, val canonical: String, val teacherIds: List<String>)

    fun ranges(source: String, word: String): List<IntRange> = SpeechQualityWordBoundary.ranges(source, word)

    fun teachers(state: SpeechQualityState, task: SpeechQualityTask): List<SpeechQualityRule> = state.rules.filter {
        it.active && it.origin == "user" && it.fingerprint == state.fingerprint &&
            (it.scopeSources == null || task.source in it.scopeSources) && it.aliases.any { alias ->
                (it.scopeSources != null || !SpeechQualityWordBoundary.standalone(alias, it.reviewConfirmed) || task.source.trim('。', '！', '？') == alias) &&
                    ranges(task.source, alias).isNotEmpty()
            }
    }.sortedByDescending { it.createdAt }

    fun reference(state: SpeechQualityState, task: SpeechQualityTask): Reference? =
        reference(task.source, teachers(state, task))

    fun reference(source: String, teachers: List<SpeechQualityRule>, strict: Boolean = true): Reference? {
        data class Span(val range: IntRange, val reading: String, val id: String)
        val spans = mutableListOf<Span>()
        for (rule in teachers) for (alias in rule.aliases.sortedByDescending(String::length)) {
            for (range in ranges(source, alias)) if (spans.none { range.first <= it.range.last && range.last >= it.range.first })
                spans += Span(range, rule.profile.nativeText, rule.id)
        }
        val morae = mutableListOf<String>()
        val literal = StringBuilder()
        fun appendPlain(part: String): Boolean {
            if (part.isEmpty()) return true
            if (part.all { it.isWhitespace() || it in "・。！？!?、，,（）()「」『』【】" }) {
                literal.append(part); return true
            }
            val reading = SpeechQualityReading.reading(part, strict) ?: return false
            val kana = SpeechQualityReading.kana(part, useContext = strict) ?: return false
            morae += reading; literal.append(kana)
            return true
        }
        var cursor = 0
        for (span in spans.sortedBy { it.range.first }) {
            if (!appendPlain(source.substring(cursor, span.range.first))) return null
            // A confirmed kana name may itself be tokenized as a proper noun. Its supplied
            // reading is authoritative; strict unknown-name checks apply only OUTSIDE it.
            val taught = SpeechQualityReading.canonical(span.reading).takeIf(String::isNotEmpty) ?: return null
            morae += taught; literal.append(span.reading); cursor = span.range.last + 1
        }
        if (!appendPlain(source.substring(cursor))) return null
        val reading = morae.joinToString("|").takeIf(String::isNotEmpty) ?: return null
        return Reference(literal.toString(), reading, spans.map { it.id }.distinct())
    }

    /** Only relevant authoritative readings and evaluator changes can wake the same recording. */
    fun key(state: SpeechQualityState, task: SpeechQualityTask): String = speechQualityHash(
        state.evaluationSignature.ifBlank { BuildConfig.SPEECH_QUALITY_EVALUATOR_SHA } + state.fingerprint + teachers(state, task).joinToString { rule ->
            "${rule.id}:${rule.profile.nativeText}:${rule.scopeSources}:${rule.tuning?.key}:${rule.pendingProof}"
        })

    fun retainable(task: SpeechQualityTask): Boolean = task.confirmed && task.captureId != null &&
        task.sampleKind in listOf("live_playback", "evidence_recheck") && task.source.isNotBlank() &&
        '`' !in task.source && "://" !in task.source && "www." !in task.source

    fun reviews(state: SpeechQualityState, now: Long = System.currentTimeMillis()): List<SpeechQualityReview> {
        data class Occurrence(val evidence: SpeechQualityEvidence, val word: String, val reading: String?)
        val occurrences = state.evidence.filter {
            it.outcome == "uncertain" && it.reason == "expected_unknown" && !SpeechQualityPolicy.textExpired(it.task, now)
        }
            .filter { reference(state, it.task) == null }.flatMap { item ->
                reviewWords(item).map { (word, reading) -> Occurrence(item, word, reading) }
            }.distinctBy { it.evidence.id to it.word }
        return occurrences.groupBy { it.word }.mapNotNull { (word, uses) ->
            val id = speechQualityHash("reading-review:$word")
            if ((state.reviewSnoozed[id] ?: 0) > now) return@mapNotNull null
            val eligible = uses.filter { occurrence ->
                // A confirmation for one ambiguous word must not be requested again because
                // another word in the same sentence still has an unknown reading.
                teachers(state, occurrence.evidence.task).none { word in it.aliases }
            }
            val item = eligible.maxByOrNull { it.evidence.assessedAt }?.evidence ?: return@mapNotNull null
            SpeechQualityReview(id, word, item.task.originalSource ?: item.task.source, item.task.source,
                eligible.mapNotNull { it.reading }.distinct().take(3), eligible.size, item.id)
        }.sortedWith(compareByDescending<SpeechQualityReview> { it.occurrences }.thenBy { it.id }).take(3)
    }

    /** Resolve a displayed confirmation against its original retained record, even if another
     * confirmation meanwhile changed the queue or already supplied a competing reading. */
    fun reviewFromEvidence(state: SpeechQualityState, id: String, evidenceId: String): SpeechQualityReview? {
        val now = System.currentTimeMillis()
        val item = state.evidence.firstOrNull { it.id == evidenceId && !SpeechQualityPolicy.textExpired(it.task, now) } ?: return null
        val (word, reading) = reviewWords(item).firstOrNull { speechQualityHash("reading-review:${it.first}") == id } ?: return null
        return SpeechQualityReview(id, word, item.task.originalSource ?: item.task.source, item.task.source,
            listOfNotNull(reading), 1, item.id)
    }

    private fun reviewWords(item: SpeechQualityEvidence): List<Pair<String, String?>> {
        val source = item.task.originalSource ?: item.task.source
        val identifiers = Regex("(?<![A-Za-z0-9_.-])[A-Za-z][A-Za-z0-9_.-]{1,23}(?![A-Za-z0-9_.-])").findAll(source).toList()
        val words = JapaneseMorphology.tokenize(source).filter { token ->
            token.surface.length in 1..24 && token.surface.any { it.isLetterOrDigit() } &&
                identifiers.none { token.position in it.range } &&
                (token.surface in item.task.source || SpeechQualityReading.reading(LamiSupertonicJapaneseText.normalize(token.surface)) == null) &&
                (token.partOfSpeechLevel2 in listOf("固有名詞", "数") || !token.isKnown)
        }.map { token -> token.surface to token.reading?.takeIf { kana(it) } }
        return (words + identifiers.map { it.value to null }).distinctBy { it.first }
    }

    fun kana(value: String): Boolean = value.length in 1..64 && value.all { it in 'ぁ'..'ゖ' || it in 'ァ'..'ヶ' || it == 'ー' } && SpeechQualityReading.canonical(value).isNotEmpty()
}

/** Conservative recovery: ambiguous or context-dependent transformations keep the raw context,
 * but never invent a word-to-phrase correspondence. Runs on the recording worker. */
internal object SpeechQualityOrigins {
    fun source(original: String?, phrase: String): String? {
        if (original == null || original.length > 512) return null
        fun equivalent(text: String) = LamiSupertonicJapaneseText.split(text).filter { it.isNotBlank() && !ChatReplyPacing.isComma(it) } == listOf(phrase)
        if (equivalent(original)) return original
        val normalized = LamiSupertonicJapaneseText.normalize(original)
        val start = normalized.indexOf(phrase)
        if (start < 0 || normalized.indexOf(phrase, start + phrase.length) >= 0) return null
        val end = start + phrase.length
        val boundaries = (0..original.length).mapNotNull { index ->
            val prefix = LamiSupertonicJapaneseText.normalize(original.substring(0, index))
            index.takeIf { prefix == normalized.substring(0, start) || prefix == normalized.substring(0, end) }?.let { it to prefix.length }
        }
        val from = boundaries.filter { it.second == start }.map { it.first }.singleOrNull() ?: return null
        val to = boundaries.filter { it.second == end }.map { it.first }.singleOrNull() ?: return null
        return original.substring(from, to).takeIf(::equivalent)
    }
}
