package io.github.ninbyo02.lami.tts

import android.media.AudioTrack
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Synthetic fixtures in an explicitly selected private diagnostic store, never the user's real-use cohort. */
class SpeechQualityEvidenceInstrumentedTest {
    @Test fun retainedAudioCanBeReviewedRecheckedAndGeneralizedAfterNativeProof() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(InstrumentationRegistry.getArguments().getString("speechQualityEvidence") == "true")
        assumeTrue(context.packageName.endsWith(".speechqualityprobe") ||
            context.packageName == "io.github.ninbyo02.lami" &&
            InstrumentationRegistry.getArguments().getString("speechQualityEvidenceOnMain") == "true")
        val foreground = QwenBenchmarkForeground.launch(context)
        val directory = context.filesDir.resolve("diagnostics/speech-quality-test-evidence-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val report = JSONObject().put("sample_kind", "controlled_synthetic_fixture").put("directory", directory.path)
        try {
            withContext(Dispatchers.IO) {
                val store = SpeechQualityStore(directory)
                store.setCollectionEnabled(true)
                val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
                store.adoptFingerprint(fingerprint)
                val legacy = checkNotNull(InstrumentationRegistry.getArguments().getString("speechQualityLegacyFingerprint"))
                val migration = SpeechQualityStore(directory.resolve("migration"))
                migration.adoptFingerprint(legacy)
                migration.update { it.study.record(SpeechQualityObservation("uncertain")) }
                assertEquals("Evaluator-only updates must preserve the actual previous playback epoch", legacy,
                    SpeechQualityFingerprint.load(context, migration.directory))
                assertEquals(1L, migration.read().study.originals)
                assertTrue(migration.read().generationSignature.isNotBlank())
                report.put("legacy_epoch_preserved", true)
                val source = "サトウさんです。"
                assertNull(SpeechQualityReading.reading(source))
                val model = supertonicAuditionModels(context, normalChatPlayback = true)
                    .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
                val samples = mutableListOf<FloatArray>()
                val session = model.open()
                try {
                    session.stream(source) { samples += it.copyOf() }
                } finally {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { session.close() }
                }
                val pcm = ChatReplyPacing.prepare(source, samples).qualitySamples()
                val capture = speechQualityHash("controlled-evidence-fixture")
                val part = "$capture:0"
                val id = speechQualityHash(fingerprint + part)
                // Deliberately shaped like a live record to exercise accounting, but confined
                // to this synthetic test store and explicitly labelled in the report.
                store.enqueue(SpeechQualityTask(id, fingerprint, source, LamiSupertonicJapaneseText.nativeInput(source),
                    5, true, null, "$id.pcm", part, System.currentTimeMillis(), captureId = capture,
                    evidenceFingerprint = fingerprint, sampleKind = "live_playback", originalSource = source), pcm)
                SpeechQualityAuditor(context, store, { true }).run(maxTasks = 1, seed = false)
                assertEquals("expected_unknown", store.read().evidence.single().reason)
                assertTrue(store.audioDirectory.resolve("$id.pcm").isFile)
                store.syncEvidence(); assertTrue(store.read().tasks.isEmpty())
                val review = SpeechQualityEvidencePolicy.reviews(store.read()).single { it.word == "サトウ" }
                val ruleId = store.confirmReview(review.id, review.evidenceId, "さとう")
                assertTrue(store.read().rules.single { it.id == ruleId }.pendingProof)
                assertNull(SpeechQualitySnapshot(fingerprint, store.read().rules).decision(source, LamiSupertonicJapaneseText.nativeInput(source)))

                // Listening must replay the retained PCM, without invoking a synthesis model.
                val heard = mutableListOf<Float>()
                val preview = withContext(Dispatchers.Main) {
                    SpeechQualityPreviewController(context, playPcm = { chunks, started ->
                        started.complete(android.os.SystemClock.elapsedRealtime())
                        for (chunk in chunks) heard.addAll(chunk.toList())
                    }, resolveModel = { error("Recorded audio must not be synthesized") }).also {
                        assertTrue(it.playRecorded(store.read().evidence.single().task, store))
                    }
                }
                try {
                    withTimeout(20_000) { preview.state.first { it.completed || it.error != null } }
                    assertNull(preview.state.value.error)
                    assertArrayEquals(SpeechQualityAudio.read(store.audioDirectory.resolve("$id.pcm")), heard.toFloatArray(), 0f)
                } finally { withContext(Dispatchers.Main) { preview.closeAndAwait() } }

                SpeechQualityAuditor(context, store, { true }).run(maxTasks = 48, millis = 300_000, seed = false, importUserReadings = true)
                val state = store.read()
                val rule = state.rules.single { it.id == ruleId }
                report.put("word_proof", state.userChecks.single { it.ruleId == ruleId }.status)
                    .put("proof_cases", state.userChecks.single { it.ruleId == ruleId }.cases.size)
                    .put("recheck_result", state.evidence.single().outcome)
                    .put("rechecks", state.evidence.single().rechecks)
                    .put("original_fixture_count", state.study.originals)
                    .put("original_uncertain_count", state.study.uncertain)
                assertFalse(report.toString(), rule.pendingProof)
                assertTrue(rule.proofSources.orEmpty().isNotEmpty())
                assertTrue(report.toString(), state.evidence.single().outcome in listOf("verified", "improved"))
                assertEquals(1L, state.study.originals)
                assertEquals(1L, state.study.uncertain)
                val snapshot = SpeechQualitySnapshot(fingerprint, state.rules)
                val unseen = "サトウさんが来ます。"
                val decision = checkNotNull(snapshot.decision(unseen, LamiSupertonicJapaneseText.nativeInput(unseen)))
                assertTrue(decision.generalized)
                assertTrue(ruleId in decision.ids)

                // Real playback path, muted only at AudioTrack, retains the original spelling.
                SpeechQualityRecorder(store).use { recorder ->
                    for (text in listOf(unseen, "歴史です。")) {
                        val done = CompletableDeferred<Boolean>()
                        val engine = LamiChatModelVoiceEngine(context, model.id,
                            fallback = { error("Local speech is required") }, resolveModel = { model }, readAheadCompleteReply = true,
                            captureFactory = { _, _ -> recorder.capture(snapshot, store.read().recordingGeneration) { done.complete(it) } },
                            playPcm = { chunks, started -> playVoicePcm(chunks, started, output = null,
                                onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) }, onTrackDrained = {}) })
                        try {
                            engine.speak(text)
                            assertTrue(withTimeout(45_000) { done.await() })
                            recorder.flush()
                            val expectedSource = LamiSupertonicJapaneseText.split(text).single()
                            val recorded = store.read().tasks.single { it.sampleKind == "test_playback" && it.source == expectedSource }
                            assertEquals(text, recorded.originalSource)
                            assertFalse(SpeechQualityMeasurement.isLive(recorded, fingerprint))
                            if (text == unseen) {
                                assertEquals(listOf(ruleId), recorded.generalizedRuleIds)
                                assertNotNull(recorded.comparisonProfile)
                                val actual = SpeechQualityAudio.read(store.audioDirectory.resolve(checkNotNull(recorded.pcm)))
                                val recognized = SpeechQualityRecognizer(context) { true }.use { it.recognize(actual) }
                                val phones = SpeechQualityPhonemeRecognizer(context) { true }.use { it.recognize(actual) }
                                val reference = checkNotNull(SpeechQualityEvidencePolicy.reference(store.read(), recorded))
                                assertEquals("correct", SpeechQualityMeasurement.reading(reference.canonical,
                                    SpeechQualityReading.reading(recognized, strict = false), phones,
                                    SpeechQualityWave.inspect(actual), SpeechQualityPhonemes.expected(reference.canonical, reference.kana)))
                                report.put("unseen_native_playback_correct", true)
                            } else assertEquals("れきしです。", recorded.source)
                        } finally { engine.shutdownAndAwait() }
                    }
                }
                assertEquals(1L, store.read().study.originals)
                report.put("original_spelling_retained", true).put("native_preview_exact_pcm", true)
                directory.resolve("report.json").writeText(report.toString(2))
            }
        } catch (failure: Throwable) {
            report.put("failure", failure.javaClass.simpleName)
            directory.resolve("report.json").writeText(report.toString(2))
            throw failure
        } finally { foreground.close() }
    }
}
