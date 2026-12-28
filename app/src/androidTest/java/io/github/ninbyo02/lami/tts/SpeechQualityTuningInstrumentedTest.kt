package io.github.ninbyo02.lami.tts

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Real PCM and recognizers; the injected failure never touches the production dictionary. */
class SpeechQualityTuningInstrumentedTest {
    private class Renderer(private val context: Context, private val threads: Int) {
        private var voice: LamiResidentPcmSession? = null
        private var controls = ""
        suspend fun render(source: String, profile: SpeechQualityProfile): SpeechQualityAuditor.Render {
            val next = "${profile.steps}:${profile.actualSpeed}:${profile.actualSeed}"
            if (voice == null || next != controls) {
                voice?.close()
                voice = supertonicAuditionModels(context, numThreads = threads, normalChatPlayback = true,
                    preparedPhraseCacheEnabled = false, generationStepsOverride = profile.steps,
                    generationSeedOverride = profile.actualSeed, useUniDic = false,
                    speechProsodyOverride = SupertonicPhraseProsody(profile.actualSpeed, 1f, profile.steps))
                    .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }.open()
                controls = next
            }
            val parts = mutableListOf<FloatArray>(); val started = android.os.SystemClock.elapsedRealtime()
            var first: Long? = null
            voice!!.stream(profile.nativeText) {
                if (first == null) first = android.os.SystemClock.elapsedRealtime() - started
                parts += it.copyOf()
            }
            val elapsed = android.os.SystemClock.elapsedRealtime() - started
            val pcm = ChatReplyPacing.prepare(source, parts).qualitySamples()
            return SpeechQualityAuditor.Render(pcm, SpeechQualityWave.inspect(pcm), elapsed, first)
        }
        suspend fun close() { voice?.close(); voice = null }
    }

    @Test fun actualRecognizersApproveARealCandidateAfterAnInjectedBaselineFailure() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("adaptivePronunciation") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val foreground = QwenBenchmarkForeground.launch(context)
        val directory = context.filesDir.resolve("diagnostics/speech-quality-test-tuning-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val store = SpeechQualityStore(directory)
        store.setCollectionEnabled(true)
        val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
        store.adoptFingerprint(fingerprint); store.addUserReading("科学", "かがく")
        val renderer = Renderer(context, 1)
        try {
            val auditor = SpeechQualityAuditor(context, store, { true }, renderOverride = { source, profile, _ ->
                // Emulate a recognizably wrong synthesis, using real speech, rather than fake ASR scores.
                val broken = profile.steps == 7 && profile.actualSeed == 42 && "かがく" in profile.nativeText
                renderer.render(source, if (broken) profile.copy(nativeText = profile.nativeText.replace("かがく", "れきし")) else profile)
            })
            auditor.run(maxTasks = 128, millis = 600_000, seed = false, importUserReadings = true)
            val state = store.read(); val check = state.userChecks.single(); val rule = state.rules.single()
            val report = JSONObject().put("injected_baseline_failure", true).put("status", check.status)
                .put("detail", check.detail).put("renders", check.progress!!.rendered)
                .put("original_reading", rule.profile.nativeText).put("candidate", rule.tuning?.nativeText)
                .put("steps", rule.tuning?.steps).put("validated_cases", check.progress.passed.size)
            context.getExternalFilesDir(null)!!.resolve("speech-quality-real-tuning.json").writeText(report.toString(2))
            assertEquals("improved", check.status)
            assertEquals("かがく", rule.profile.nativeText)
            assertNotNull(rule.tuning)
            assertTrue(check.progress.baseline.any { !it.passed })
            assertEquals(check.cases.size * 2, check.progress.passed.size)
            assertTrue(check.progress.passed.all { it.passed })
            assertEquals(rule.tuning, check.progress.candidate)
            assertEquals(rule.tuning!!.steps, SpeechQualitySnapshot(fingerprint, state.rules).decision("科学", rule.baselineNative)!!.steps)
        } finally { renderer.close(); foreground.close() }
    }

    @Test fun playbackUsesTheValidatedSeedSpeedAndStepsAndAgreesAcrossThreadCounts() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("adaptivePronunciation") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val foreground = QwenBenchmarkForeground.launch(context)
        val source = "かがく"; val native = LamiSupertonicJapaneseText.nativeInput(source)
        val tuning = SpeechQualityProfile("カガク", 9, speed = .97f, seed = 17)
        val rule = SpeechQualityRule("test-tuning", "test-voice", source, native, SpeechQualityProfile(source, 7), "user", 0,
            aliases = listOf(source), nativeAliases = listOf(native, source).distinct(), tuning = tuning)
        val snapshot = SpeechQualitySnapshot("test-voice", listOf(rule))
        val live = supertonicAuditionModels(context, numThreads = 6, normalChatPlayback = true, preparedPhraseCacheEnabled = false)
            .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }.open()
        val six = Renderer(context, 6); val one = Renderer(context, 1)
        val phones = SpeechQualityPhonemeRecognizer(context) { true }
        try {
            val parts = mutableListOf<FloatArray>()
            withContext(SpeechQualityCapture(snapshot, false)) { live.stream(source) { parts += it.copyOf() } }
            val actual = ChatReplyPacing.prepare(source, parts).qualitySamples()
            val reference = six.render(source, tuning)
            val learning = one.render(source, tuning)
            assertEquals(reference.pcm.size, actual.size)
            val rmsError = kotlin.math.sqrt(actual.indices.sumOf { i ->
                val delta = (actual[i] - reference.pcm[i]).toDouble(); delta * delta
            } / actual.size)
            assertTrue("通常再生と検査で同じ設定を使います: rms error=$rmsError", rmsError < .0001)
            val expected = SpeechQualityPhonemes.expected(SpeechQualityReading.canonical(source), source)!!
            val livePhones = phones.recognize(actual); val learningPhones = phones.recognize(learning.pcm)
            assertTrue(SpeechQualityPhonemes.matches(expected, livePhones.phones))
            assertTrue(SpeechQualityPhonemes.matches(expected, learningPhones.phones))
            assertTrue(livePhones.confidence >= SpeechQualityUserAssessment.MIN_CONFIDENCE)
            assertTrue(learningPhones.confidence >= SpeechQualityUserAssessment.MIN_CONFIDENCE)
            val report = JSONObject().put("steps", 9).put("speed", .97).put("seed", 17)
                .put("live_reference_rms_error", rmsError).put("live_frames", actual.size)
                .put("learning_frames", learning.pcm.size).put("live_phones", livePhones.phones)
                .put("learning_phones", learningPhones.phones).put("passed", true)
            context.getExternalFilesDir(null)!!.resolve("speech-quality-playback-parity.json").writeText(report.toString(2))
        } finally { phones.close(); live.close(); six.close(); one.close(); foreground.close() }
    }
}
