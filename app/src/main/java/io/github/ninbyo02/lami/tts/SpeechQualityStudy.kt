package io.github.ninbyo02.lami.tts

import androidx.annotation.Keep
import org.json.JSONObject

internal data class SpeechQualityObservation(val actual: String, val generalized: Boolean = false,
    val heldOut: Boolean = false, val before: String? = null, val sourceHash: String = "")

@Keep
internal data class SpeechQualityStudyDay(val day: Long, var pairs: Long = 0, var beforeErrors: Long = 0,
    var actualErrors: Long = 0, var improved: Long = 0, var regressed: Long = 0, var uncertain: Long = 0)

@Keep
internal data class SpeechQualityStudyPrevious(val fingerprint: String, val startedAt: Long, val lastAt: Long,
    val pairs: Long, val beforeErrors: Long, val actualErrors: Long)

/** Counts actual playback separately from its regenerated counterfactual; never calls replay "original". */
@Keep
internal data class SpeechQualityStudy(
    var fingerprint: String = "", var startedAt: Long = 0, var lastAt: Long = 0,
    var originals: Long = 0, var correct: Long = 0, var errors: Long = 0, var uncertain: Long = 0, var audioErrors: Long = 0,
    var generalized: Long = 0, var proofExcluded: Long = 0, var pairEligible: Long = 0, var pairUncertain: Long = 0,
    var pairs: Long = 0, var beforeErrors: Long = 0, var actualErrors: Long = 0,
    var improved: Long = 0, var regressed: Long = 0, var bothCorrect: Long = 0, var bothWrong: Long = 0,
    val contexts: MutableList<String> = mutableListOf(), var contextLimitReached: Boolean = false,
    val days: MutableList<SpeechQualityStudyDay> = mutableListOf(), var previous: SpeechQualityStudyPrevious? = null,
) {
    val beforeRate: Double? get() = if (pairs == 0L) null else 100.0 * beforeErrors / pairs
    val actualRate: Double? get() = if (pairs == 0L) null else 100.0 * actualErrors / pairs
    val enoughContexts: Boolean get() = pairs >= 20 && contexts.size >= 5

    fun forModel(next: String): SpeechQualityStudy = if (fingerprint == next) this else SpeechQualityStudy(fingerprint = next,
        previous = if (originals == 0L) previous else SpeechQualityStudyPrevious(fingerprint, startedAt, lastAt, pairs, beforeErrors, actualErrors))

    fun record(observation: SpeechQualityObservation, now: Long = System.currentTimeMillis(),
        day: Long = java.time.LocalDate.now().toEpochDay()) {
        require(observation.actual in listOf("correct", "error", "uncertain", "audio_error"))
        if (startedAt == 0L) startedAt = now
        lastAt = maxOf(lastAt, now); originals++
        when (observation.actual) {
            "correct" -> correct++
            "error" -> errors++
            "audio_error" -> audioErrors++
            else -> uncertain++
        }
        if (!observation.generalized) return
        generalized++
        if (!observation.heldOut) { proofExcluded++; return }
        pairEligible++
        val bucket = days.firstOrNull { it.day == day } ?: SpeechQualityStudyDay(day).also { days += it }
        while (days.size > 14) days.removeAt(days.indices.minBy { days[it].day })
        if (observation.before !in listOf("correct", "error") || observation.actual !in listOf("correct", "error")) {
            pairUncertain++; bucket.uncertain++; return
        }
        pairs++; bucket.pairs++
        if (observation.before == "error") { beforeErrors++; bucket.beforeErrors++ }
        if (observation.actual == "error") { actualErrors++; bucket.actualErrors++ }
        when {
            observation.before == "error" && observation.actual == "correct" -> { improved++; bucket.improved++ }
            observation.before == "correct" && observation.actual == "error" -> { regressed++; bucket.regressed++ }
            observation.actual == "correct" -> bothCorrect++
            else -> bothWrong++
        }
        if (observation.sourceHash !in contexts) {
            if (contexts.size < 512) contexts += observation.sourceHash else contextLimitReached = true
        }
    }

    fun valid(): Boolean = runCatching {
        listOf(originals, correct, errors, uncertain, audioErrors, generalized, proofExcluded, pairEligible, pairUncertain,
            pairs, beforeErrors, actualErrors, improved, regressed, bothCorrect, bothWrong).all { it >= 0 } &&
            originals == correct + errors + uncertain + audioErrors && generalized <= originals &&
            generalized == proofExcluded + pairEligible && pairEligible == pairs + pairUncertain &&
            pairs == improved + regressed + bothCorrect + bothWrong && beforeErrors == improved + bothWrong &&
            actualErrors == regressed + bothWrong && contexts.size <= 512 && contexts.distinct().size == contexts.size &&
            contexts.all { it.matches(Regex("[a-f0-9]{64}")) } && days.size <= 14 && days.map { it.day }.distinct().size == days.size
    }.getOrDefault(false)

    /** Safe to export: aggregate counts only, without utterances, recordings or context hashes. */
    fun report(): JSONObject = JSONObject().put("schema", 1).put("model_fingerprint", fingerprint)
        .put("started_at", startedAt).put("last_at", lastAt).put("original_playbacks", originals)
        .put("reading_correct", correct).put("reading_errors", errors).put("uncertain", uncertain).put("audio_errors", audioErrors)
        .put("generalized_playbacks", generalized).put("validation_contexts_excluded", proofExcluded)
        .put("eligible_pairs", pairEligible).put("indeterminate_pairs", pairUncertain).put("determinate_pairs", pairs)
        .put("distinct_contexts", contexts.size).put("context_count_capped", contextLimitReached)
        .put("baseline_kind", "regenerated_without_generalized_rule_cpu").put("actual_kind", "completed_playback_pcm")
        .put("baseline_reading_errors", beforeErrors).put("actual_reading_errors", actualErrors)
        .put("baseline_error_percent", beforeRate ?: JSONObject.NULL).put("actual_error_percent", actualRate ?: JSONObject.NULL)
        .put("improved_pairs", improved).put("regressed_pairs", regressed).put("both_correct", bothCorrect).put("both_wrong", bothWrong)
        .put("status", if (pairs == 0L) "awaiting_real_use_data" else if (!enoughContexts) "limited_data" else "descriptive_auto_evaluation")
}

internal object SpeechQualityMeasurement {
    fun reading(expected: String?, textReading: String?, phones: SpeechQualityPhones?, wave: SpeechQualityWave,
        reference: String?): String {
        if (!wave.healthy) return "audio_error"
        if (expected == null || reference == null || phones == null || !phones.confidence.isFinite() || !phones.weakest.isFinite() ||
            phones.confidence < SpeechQualityUserAssessment.MIN_CONFIDENCE ||
            phones.weakest < SpeechQualityUserAssessment.MIN_PHONE_CONFIDENCE) return "uncertain"
        if (!SpeechQualityPhonemes.matches(reference, phones.phones)) return "error"
        return if (textReading == expected) "correct" else "uncertain"
    }

    fun isLive(task: SpeechQualityTask, fingerprint: String) = task.sampleKind == "live_playback" && task.confirmed &&
        task.pcm != null && task.captureId != null && task.evidenceFingerprint == fingerprint && task.fingerprint == fingerprint &&
        task.captureId.matches(Regex("[a-f0-9]{64}")) && task.context.startsWith("${task.captureId}:") &&
        task.context.matches(Regex("[a-f0-9]{64}:[0-9]+")) && task.id == speechQualityHash(fingerprint + task.context)
}
