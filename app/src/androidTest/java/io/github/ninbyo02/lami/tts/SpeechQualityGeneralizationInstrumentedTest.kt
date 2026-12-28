package io.github.ninbyo02.lami.tts

import android.media.AudioTrack
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Controlled native checks. These recordings must never be reported as real-use improvement. */
class SpeechQualityGeneralizationInstrumentedTest {
    @Test fun nativeProofPrecedesNewSentencePlaybackAndTestAudioCannotEnterTheStudy() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(InstrumentationRegistry.getArguments().getString("speechQualityGeneralization") == "true")
        assumeTrue(context.packageName.endsWith(".speechqualityprobe"))
        val directory = context.filesDir.resolve("diagnostics/speech-quality-test-generalization-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val report = JSONObject().put("sample_kind", "controlled_test").put("directory", directory.path)
        val foreground = QwenBenchmarkForeground.launch(context)
        try {
            withContext(Dispatchers.IO) {
                val store = SpeechQualityStore(directory)
                store.setCollectionEnabled(true)
                val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
                store.adoptFingerprint(fingerprint)
                // A synthetic, localized error proposes the lexical correction. Native audio,
                // ASR, independent phones and waveform checks must validate all six cases.
                val wrongReading = checkNotNull(SpeechQualityReading.reading("科学"))
                val wrongPhones = SpeechQualityPhones(checkNotNull(SpeechQualityPhonemes.expected(wrongReading)), .99f, .98f)
                val transfer = checkNotNull(SpeechQualityTransfers.propose("天気", SpeechQualityProfile("てんき", 7), wrongPhones))
                store.update { it.rules += SpeechQualityRule("controlled-parent", fingerprint, "天気",
                    LamiSupertonicJapaneseText.nativeInput("天気"), SpeechQualityProfile("てんき", 7), "auto",
                    System.currentTimeMillis(), transfer = transfer) }
                val source = "天気を調べます。"
                assertNull(SpeechQualitySnapshot(fingerprint, store.read().rules).decision(source, LamiSupertonicJapaneseText.nativeInput(source)))
                SpeechQualityAuditor(context, store, { true }).run(maxTasks = 16, millis = 300_000, seed = false)
                val rule = SpeechQualityStore(directory).read().rules.single()
                report.put("transfer_status", rule.transfer?.status).put("transfer_detail", rule.transfer?.detail)
                    .put("baseline_cases", rule.transfer?.baseline?.size).put("checked_cases", rule.transfer?.checked?.size)
                assertEquals(report.toString(), "verified", rule.transfer?.status)
                assertTrue(SpeechQualityTransfers.complete(rule.transfer!!))
                val snapshot = SpeechQualitySnapshot(fingerprint, listOf(rule))
                val cases = JSONArray(); report.put("playback_cases", cases)
                SpeechQualityRecorder(store).use { recorder ->
                    for ((normalChat, text) in listOf(true to source, false to "天気の話です。")) {
                        assertEquals("The fixture must retain its word through the real speech frontend", text,
                            LamiSupertonicJapaneseText.split(SpeechTextBuilder.build(text)).single())
                        val done = CompletableDeferred<Boolean>()
                        val model = supertonicAuditionModels(context, normalChatPlayback = normalChat)
                            .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
                        val engine = LamiChatModelVoiceEngine(context, model.id,
                            fallback = { error("Local voice is required") }, resolveModel = { model }, readAheadCompleteReply = true,
                            captureFactory = { _, _ -> recorder.capture(snapshot, store.read().recordingGeneration) { done.complete(it) } },
                            playPcm = { chunks, started -> playVoicePcm(chunks, started, output = null,
                                onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) }, onTrackDrained = {}) })
                        try {
                            engine.speak(text)
                            assertTrue("Playback must finish without an underrun", withTimeout(45_000) { done.await() })
                            recorder.flush()
                        } finally { engine.shutdownAndAwait() }
                        val tasks = store.read().tasks
                        val task = checkNotNull(tasks.singleOrNull { it.source == text }) {
                            "Expected source $text; recorded sources: ${tasks.map { it.source }}"
                        }
                        assertEquals("test_playback", task.sampleKind)
                        assertEquals(listOf(rule.id), task.generalizedRuleIds)
                        assertEquals(LamiSupertonicJapaneseText.nativeInput(text), task.comparisonProfile?.nativeText)
                        val samples = SpeechQualityAudio.read(store.audioDirectory.resolve(checkNotNull(task.pcm)))
                        val transcript = SpeechQualityRecognizer(context) { true }.use { it.recognize(samples) }
                        val phones = SpeechQualityPhonemeRecognizer(context) { true }.use { it.recognize(samples) }
                        val expected = checkNotNull(SpeechQualityReading.reading(text))
                        assertEquals("correct", SpeechQualityMeasurement.reading(expected,
                            SpeechQualityReading.reading(transcript, strict = false), phones,
                            SpeechQualityWave.inspect(samples), SpeechQualityTransfers.reference(text)))
                        cases.put(JSONObject().put("mode", if (normalChat) "prepared" else "streaming")
                            .put("source", text).put("recognized", transcript).put("frames", samples.size))
                    }
                }
                SpeechQualityAuditor(context, store, { true }).run(maxTasks = 4, millis = 120_000, seed = false)
                assertEquals(0L, store.read().study.originals)
                assertEquals(0L, store.read().study.pairs)
                report.put("test_playbacks_excluded", true).put("passed", true)
            }
        } catch (failure: Throwable) {
            report.put("passed", false).put("failure", failure.toString()); throw failure
        } finally {
            directory.resolve("report.json").writeText(report.toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("speech_quality_generalization_report", report.toString()) })
            foreground.close()
        }
    }
}
