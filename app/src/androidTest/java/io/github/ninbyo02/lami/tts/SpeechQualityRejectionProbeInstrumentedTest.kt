package io.github.ninbyo02.lami.tts

import android.app.job.JobScheduler
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Diagnoses held candidates; it does not relax adoption criteria or alter production readings. */
class SpeechQualityRejectionProbeInstrumentedTest {
    @Test fun measuresEveryGateForTheControlledGreeting() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("continualSpeechQuality") == "true")
        val context = instrumentation.targetContext
        assumeTrue(context.packageName.endsWith(".speechqualityprobe"))
        context.getSystemService(JobScheduler::class.java).cancel(SpeechQualityJobs.PERIODIC)
        val directory = context.filesDir.resolve("diagnostics/speech-quality-test-rejections-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val foreground = QwenBenchmarkForeground.launch(context)
        val report = JSONObject().put("directory", directory.path)
        val rows = JSONArray(); report.put("cases", rows)
        val sessions = mutableMapOf<Int, LamiResidentPcmSession>()
        try {
            val source = "こんにちは"
            val native = LamiSupertonicJapaneseText.nativeInput(source)
            val expected = checkNotNull(SpeechQualityReading.reading(source))
            val reference = checkNotNull(SpeechQualityPhonemes.expected(expected, SpeechQualityReading.kana(source)))
            suspend fun render(profile: SpeechQualityProfile): SpeechQualityAuditor.Render {
                val voice = sessions.getOrPut(profile.steps) {
                    supertonicAuditionModels(context, normalChatPlayback = true, numThreads = 1,
                        preparedPhraseCacheEnabled = false, generationStepsOverride = profile.steps,
                        speechProsodyOverride = SupertonicPhraseProsody(profile.actualSpeed, 1f, profile.steps),
                        useUniDic = false, generationSeedOverride = profile.actualSeed)
                        .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }.open()
                }
                val blocks = mutableListOf<FloatArray>(); val start = SystemClock.elapsedRealtime()
                voice.stream(profile.nativeText) { blocks += it.copyOf() }
                val elapsed = SystemClock.elapsedRealtime() - start
                val pcm = ChatReplyPacing.prepare(source, blocks).qualitySamples()
                return SpeechQualityAuditor.Render(pcm, SpeechQualityWave.inspect(pcm), elapsed)
            }
            val baseline = render(SpeechQualityProfile(native, 5))
            SpeechQualityAudio.write(directory.resolve("baseline.pcm"), baseline.pcm)
            val matchedBaselines = listOf(baseline,
                render(SpeechQualityProfile(native.trimEnd('。', '.', '！', '!', '？', '?') + "。", 5)),
                render(SpeechQualityProfile("「" + native.trimEnd('。', '.', '！', '!', '？', '?') + "」", 5)))
            val task = SpeechQualityTask(speechQualityHash("rejection-control"), "f".repeat(64), source, native, 5, true,
                null, null, "diagnostic", System.currentTimeMillis())
            val candidates = SpeechQualityPolicy.candidates(task)
            SpeechQualityRecognizer(context) { true }.use { recognizer ->
                SpeechQualityPhonemeRecognizer(context) { true }.use { phones ->
                    report.put("baseline_transcript", recognizer.recognize(baseline.pcm))
                        .put("baseline_frames", baseline.wave.frames).put("baseline_pitch", baseline.wave.pitch)
                        .put("baseline_rms", baseline.wave.rms).put("baseline_phones", phones.recognize(baseline.pcm).phones)
                        .put("expected_phones", reference).put("candidate_count", candidates.size)
                    for ((index, candidate) in candidates.withIndex()) {
                        val variants = listOf(candidate.nativeText,
                            candidate.nativeText.trimEnd('。', '.', '！', '!', '？', '?') + "。",
                            "「" + candidate.nativeText.trimEnd('。', '.', '！', '!', '？', '?') + "」").distinct()
                        for ((variant, input) in variants.withIndex()) {
                            val audio = render(candidate.copy(nativeText = input))
                            val transcript = recognizer.recognize(audio.pcm)
                            val phonemes = phones.recognize(audio.pcm)
                            val row = JSONObject().put("candidate", index).put("variant", variant).put("input", input)
                                .put("steps", candidate.steps).put("transcript", transcript)
                                .put("asr_matches", SpeechQualityReading.reading(transcript, strict = false) == expected)
                                .put("phones", phonemes.phones).put("phones_match", SpeechQualityPhonemes.matches(reference, phonemes.phones))
                                .put("confidence", phonemes.confidence.toDouble()).put("weakest", phonemes.weakest.toDouble())
                                .put("phone_reliable", phonemes.confidence >= SpeechQualityUserAssessment.MIN_CONFIDENCE &&
                                    phonemes.weakest >= SpeechQualityUserAssessment.MIN_PHONE_CONFIDENCE)
                                .put("wave_healthy", audio.wave.healthy).put("duration_ratio", audio.wave.frames.toDouble() / baseline.wave.frames)
                                .put("pitch_ratio", audio.wave.pitch.toDouble() / baseline.wave.pitch)
                                .put("rms_ratio", audio.wave.rms.toDouble() / baseline.wave.rms)
                                .put("comparable", SpeechQualityPolicy.comparable(baseline.wave, audio.wave))
                                .put("matched_pitch_ratio", audio.wave.pitch.toDouble() / matchedBaselines[variant].wave.pitch)
                                .put("matched_rms_ratio", audio.wave.rms.toDouble() / matchedBaselines[variant].wave.rms)
                                .put("matched_comparable", SpeechQualityPolicy.comparable(matchedBaselines[variant].wave, audio.wave))
                                .put("latency_passes", audio.millis <= maxOf(1_200L, baseline.millis * 3 / 2 + 200))
                            rows.put(row)
                            SpeechQualityAudio.write(directory.resolve("candidate-$index-$variant.pcm"), audio.pcm)
                        }
                    }
                }
            }
            report.put("diagnostic_completed", true)
        } finally {
            for (voice in sessions.values) voice.close()
            directory.resolve("report.json").writeText(report.toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("speech_quality_rejection_report", report.toString()) })
            foreground.close()
        }
    }
}
