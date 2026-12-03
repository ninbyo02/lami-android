package io.github.ninbyo02.lami.tts

import androidx.annotation.Keep

@Keep
internal data class SpeechQualityUserEvidence(
    val caseIndex: Int, val round: Int, val transcript: String, val transcriptReading: String?,
    val expectedPhones: String, val phones: SpeechQualityPhones?, val wave: SpeechQualityWave,
    val synthesisMillis: Long, val firstAudioMillis: Long?, val issues: List<String>,
) {
    val passed: Boolean get() = issues.isEmpty()
}

/** Small checkpoints, not retained training audio; a worker renders at most one case per claim. */
@Keep
internal data class SpeechQualityUserProgress(
    val baseline: List<SpeechQualityUserEvidence> = emptyList(),
    val candidate: SpeechQualityProfile? = null,
    val passed: List<SpeechQualityUserEvidence> = emptyList(),
    val tried: List<String> = emptyList(),
    val last: SpeechQualityUserEvidence? = null,
    val failures: Map<String, Int> = emptyMap(),
    val rendered: Int = 0,
)

internal object SpeechQualityUserAssessment {
    const val MIN_CONFIDENCE = .70f
    const val MIN_PHONE_CONFIDENCE = .20f

    fun inspect(caseIndex: Int, round: Int, expectedMorae: String, transcript: String, reading: String?,
        phones: SpeechQualityPhones?, audio: SpeechQualityAuditor.Render, reference: SpeechQualityUserEvidence? = null,
        phoneReference: String? = null): SpeechQualityUserEvidence {
        val expected = (phoneReference ?: SpeechQualityPhonemes.expected(expectedMorae)).orEmpty()
        val issues = mutableListOf<String>()
        when {
            expected.isEmpty() -> issues += "unsupported"
            phones == null || !phones.confidence.isFinite() || !phones.weakest.isFinite() -> issues += "phone_unknown"
            !SpeechQualityPhonemes.matches(expected, phones.phones) -> issues += if (phones.phones.split(' ').size < expected.split(' ').size) "reading_missing" else "reading"
            phones.confidence < MIN_CONFIDENCE || phones.weakest < MIN_PHONE_CONFIDENCE -> issues += "phone_uncertain"
        }
        val wave = audio.wave
        if (wave.frames <= 2_400 || wave.peak <= .001f) issues += "silent"
        if (wave.clipped != 0) issues += "clipping"
        if (wave.internalQuietMs > 300) issues += "gap"
        if (wave.pitch <= 0 || !wave.pitch.isFinite()) issues += "pitch_unknown"
        if ((wave.pitchJumps ?: 0) > 0) issues += "pitch_jump"
        if (reference != null) {
            val before = reference.wave
            if (before.pitch > 0 && wave.pitch > 0 && wave.pitch / before.pitch !in .85f..1.15f) issues += "pitch"
            val observedLength = reference.phones?.phones?.split(' ')?.filter(String::isNotBlank)?.size ?: 0
            val expectedLength = expected.split(' ').filter(String::isNotBlank).size
            if (observedLength > 0 && before.frames > 2_400) {
                val factor = (expectedLength.toFloat() / observedLength).coerceIn(.6f, 2f)
                val duration = wave.frames.toFloat() / before.frames / factor
                if (duration < .8f) issues += "fast"
                if (duration > 1.3f) issues += "slow"
            }
            if (before.rms > .001f && wave.rms / before.rms !in .65f..1.4f) issues += "volume"
            if (audio.millis > maxOf(1_200L, reference.synthesisMillis * 3 / 2 + 200)) issues += "latency"
            if (audio.firstAudioMillis != null && reference.firstAudioMillis != null &&
                audio.firstAudioMillis > maxOf(600L, reference.firstAudioMillis * 3 / 2 + 100)) issues += "latency"
        }
        return SpeechQualityUserEvidence(caseIndex, round, transcript.take(512), reading?.take(1024), expected,
            phones, wave, audio.millis, audio.firstAudioMillis, issues.distinct())
    }

    fun label(issue: String): String = when (issue) {
        "unsupported" -> "読みの音素変換に未対応"
        "phone_unknown" -> "音素を判定できない"
        "phone_uncertain" -> "音素認識の確信度が不足"
        "reading_missing" -> "音の抜けの疑い"
        "reading" -> "音の違いの疑い"
        "silent" -> "音声が短すぎる、または無音"
        "clipping" -> "音割れ"
        "gap" -> "語中の無音が長い"
        "pitch_unknown" -> "声の高さを判定できない"
        "pitch_jump" -> "声の高さが急変"
        "pitch" -> "声の高さが変わりすぎる"
        "fast" -> "話す速さが急に上がる"
        "slow" -> "発話が長くなりすぎる"
        "volume" -> "音量が変わりすぎる"
        "latency" -> "合成の待ち時間が増えすぎる"
        "unstable" -> "繰り返し時の発話が不安定"
        else -> "再確認が必要"
    }

    fun detail(check: SpeechQualityUserCheck, evidence: SpeechQualityUserEvidence): String {
        val name = check.cases.getOrNull(evidence.caseIndex)?.label ?: "発話"
        val issues = evidence.issues.take(3).joinToString("・", transform = ::label)
        return "$name・${evidence.round + 1}回目：$issues"
    }

    fun stable(previous: SpeechQualityUserEvidence, next: SpeechQualityUserEvidence): Boolean =
        previous.wave.pitch > 0 && next.wave.pitch / previous.wave.pitch in .9f..1.1f &&
            next.wave.frames.toFloat() / previous.wave.frames.coerceAtLeast(1) in .9f..1.1f

    fun valid(progress: SpeechQualityUserProgress, cases: Int): Boolean = runCatching {
        progress.baseline.size <= cases * SpeechQualityUserReadings.REPEATS &&
            progress.passed.size <= cases * SpeechQualityUserReadings.REPEATS &&
            progress.tried.size <= SpeechQualityUserReadings.MAX_CANDIDATES && progress.failures.size <= 24 &&
            progress.rendered in 0..1024 && (progress.baseline + progress.passed + listOfNotNull(progress.last)).all {
                it.caseIndex in 0 until cases && it.round in 0 until SpeechQualityUserReadings.REPEATS &&
                    it.transcript.length <= 512 && it.expectedPhones.length <= 1024 && it.issues.size <= 16 &&
                    (it.phones == null || it.phones.phones.length <= 2048 && it.phones.positionsMs.size <= 512)
            }
    }.getOrDefault(false)
}
