package io.github.ninbyo02.lami.tts

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Exercises the shipped CPU voice and both recognizers without altering the user's dictionary. */
class SpeechQualityAdaptiveInstrumentedTest {
    @Test fun checksSavedWordsResumesAndOnlyAdoptsRepeatedlyValidatedProfiles() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("adaptivePronunciation") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation(); val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/speech-quality-test-adaptive-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val store = SpeechQualityStore(directory)
        store.setCollectionEnabled(true)
        val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
        store.adoptFingerprint(fingerprint)
        val saved = SpeechQualityStore.production(context).read().rules.filter { it.active && it.origin == "user" }.sortedBy { it.createdAt }
        val selected = saved.filter { (it.aliases.firstOrNull() ?: it.source) in listOf("Nature Remo", "Nature Remoが", "確認事項", "意図通り", "物語") }
        assertEquals("現行の登録語を、独立した検査用領域へコピーします", 5, selected.size)
        for (rule in selected) store.addUserReading(rule.aliases.firstOrNull() ?: rule.source, rule.profile.nativeText)
        val dictionary = store.read().rules.associate { it.id to it.profile }
        val foreground = QwenBenchmarkForeground.launch(context)
        val report = JSONObject().put("directory", directory.path)
        instrumentation.sendStatus(0, Bundle().apply { putString("adaptive_directory", directory.path) })
        try {
            SpeechQualityAuditor(context, store, { true }).run(maxTasks = 3, seed = false, importUserReadings = true)
            val checkpoints = store.read().userChecks.associate { it.ruleId to it.progress?.baseline.orEmpty() }
            assertEquals(3, checkpoints.values.sumOf { it.size })
            val reopened = SpeechQualityStore(directory)
            SpeechQualityAuditor(context, reopened, { true }).run(maxTasks = 512, millis = 900_000, seed = false, importUserReadings = true)
            val state = reopened.read()
            assertEquals(dictionary, state.rules.associate { it.id to it.profile })
            assertEquals(5, state.userChecks.size)
            assertTrue(state.userChecks.none { it.pending })
            for (check in state.userChecks) {
                assertEquals(checkpoints[check.ruleId], check.progress!!.baseline.take(checkpoints.getValue(check.ruleId).size))
                assertTrue(check.detail, check.detail.isNotBlank())
                val rule = state.rules.single { it.id == check.ruleId }
                when (check.status) {
                    "verified" -> assertTrue(check.progress.baseline.size == check.cases.size * 2 && check.progress.baseline.all { it.passed })
                    "improved" -> {
                        assertNotNull(rule.tuning)
                        assertTrue(SpeechQualityUserReadings.validTuning(check.reading, rule.tuning!!))
                        assertEquals(check.cases.size * 2, check.progress.passed.size)
                        assertTrue(check.progress.passed.all { it.passed })
                        assertEquals(rule.tuning, check.progress.candidate)
                    }
                    "deferred" -> assertNotNull(check.progress.last)
                    else -> fail(check.status)
                }
            }
            val cached = state.userChecks
            SpeechQualityAuditor(context, reopened, { true }).run(maxTasks = 1, seed = false, importUserReadings = true)
            assertEquals(cached, reopened.read().userChecks)
            report.put("checks", JSONArray(state.userChecks.map { check ->
                JSONObject().put("word", check.word).put("reading", check.reading).put("status", check.status)
                    .put("detail", check.detail).put("conditions", check.cases.size).put("renders", check.progress!!.rendered)
                    .put("attempts", check.progress.tried.size).put("failures", JSONObject(check.progress.failures))
                    .put("last_expected_phones", check.progress.last?.expectedPhones)
                    .put("last_actual_phones", check.progress.last?.phones?.phones)
            })).put("checkpoint_resume_verified", true).put("dictionary_preserved", true).put("passed", true)
        } finally {
            directory.resolve("report.json").writeText(report.toString(2))
            foreground.close()
        }
    }

    @Test fun independentPhonemeRecognitionRejectsKnownWrongReadings() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("adaptivePronunciation") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation(); val context = instrumentation.targetContext
        val foreground = QwenBenchmarkForeground.launch(context)
        val voice = supertonicAuditionModels(context, numThreads = 1, preparedPhraseCacheEnabled = false,
            generationStepsOverride = 7, useUniDic = false).single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }.open()
        val recognizer = SpeechQualityPhonemeRecognizer(context) { true }
        val rows = JSONArray()
        try {
            for ((spoken, wrong) in listOf("かがく" to "れきし", "れきし" to "かがく", "じゅうしちにち" to "じゅうななにち",
                "じゅうななにち" to "じゅうしちにち", "ぎょうしゃ" to "びょうしゃ", "よろしけれ" to "よろしければ")) {
                val pcm = voice.synthesize(spoken)
                val phones = recognizer.recognize(pcm)
                val wrongPhones = SpeechQualityPhonemes.expected(SpeechQualityReading.canonical(wrong))!!
                assertNotEquals("$spoken の音声を $wrong として採用しない", wrongPhones, phones.phones)
                if (spoken in listOf("かがく", "れきし")) assertEquals(SpeechQualityPhonemes.expected(SpeechQualityReading.canonical(spoken)), phones.phones)
                rows.put(JSONObject().put("spoken", spoken).put("wrong_reference", wrong).put("phones", phones.phones)
                    .put("confidence", phones.confidence.toDouble()).put("weakest", phones.weakest.toDouble()))
            }
            val file = context.getExternalFilesDir(null)!!.resolve("speech-quality-phoneme-controls.json")
            file.writeText(JSONObject().put("controls", rows).put("passed", true).toString(2))
        } finally { recognizer.close(); voice.close(); foreground.close() }
    }
}
