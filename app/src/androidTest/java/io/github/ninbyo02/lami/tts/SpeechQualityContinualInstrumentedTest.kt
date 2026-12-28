package io.github.ninbyo02.lami.tts

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.media.AudioTrack
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in probes of continual correction, using synthetic text and an isolated application. */
class SpeechQualityContinualInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private suspend fun probe(name: String, foreground: Boolean = true,
        block: suspend (File, JSONObject) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("continualSpeechQuality") == "true")
        assumeTrue("This probe must not touch the ordinary application", context.packageName.endsWith(".speechqualityprobe"))
        val directory = context.filesDir.resolve("diagnostics/speech-quality-test-$name-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val report = JSONObject().put("directory", directory.path).put("package", context.packageName)
        val visible = if (foreground) QwenBenchmarkForeground.launch(context) else null
        try {
            withContext(Dispatchers.IO) { block(directory, report) }
            report.put("passed", true)
        } catch (failure: Throwable) {
            report.put("passed", false).put("failure", failure.toString())
            throw failure
        } finally {
            directory.resolve("report.json").writeText(report.toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("continual_speech_quality_report", report.toString()) })
            visible?.close()
        }
    }

    @Test fun savedCorrectionReachesNewSentencesAndUndoRestoresWarmAudio() = runBlocking<Unit> {
        probe("transfer") { directory, report ->
            val store = SpeechQualityStore(directory)
            store.setCollectionEnabled(true)
            val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
            store.adoptFingerprint(fingerprint)
            // Controlled wrong dictionary entry; this is not a naturally observed model error.
            store.addUserReading("科学", "れきし")
            val previous = SpeechQualitySnapshot(fingerprint, store.read().rules)
            val voice = supertonicAuditionModels(context, normalChatPlayback = true, preparedPhraseCacheEnabled = true)
                .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }.open()
            val rows = JSONArray()
            report.put("cases", rows).put("fault", "controlled_wrong_saved_reading")
            SpeechQualityRecognizer(context) { true }.use { recognizer ->
                try {
                    suspend fun render(stage: String, source: String, snapshot: SpeechQualitySnapshot, expected: String) {
                        val blocks = mutableListOf<FloatArray>()
                        withContext(SpeechQualityCapture(snapshot, false)) {
                            voice.streamReply(flowOf(source)) { blocks += it.copyOf() }
                        }
                        val pcm = FloatArray(blocks.sumOf { it.size }); var offset = 0
                        for (part in blocks) { part.copyInto(pcm, offset); offset += part.size }
                        val recognized = recognizer.recognize(pcm)
                        val row = JSONObject().put("stage", stage).put("source", source).put("expected", expected)
                            .put("recognized", recognized).put("samples", pcm.size)
                        rows.put(row)
                        SpeechQualityAudio.write(directory.resolve("case-${rows.length()}.pcm"), pcm)
                        assertEquals(row.toString(), SpeechQualityReading.reading(expected),
                            SpeechQualityReading.reading(recognized, strict = false))
                    }
                    render("wrong_saved_reading", "科学", previous, "歴史")
                    val correctedId = store.addUserReading("科学", "かがく")
                    val corrected = SpeechQualitySnapshot(fingerprint, SpeechQualityStore(directory).read().rules)
                    // These sentence contexts were not used when saving or checking the correction.
                    for (source in listOf("科学", "科学を学びます。", "科学の話です。", "歴史を調べます。"))
                        render("corrected", source, corrected, source)
                    assertEquals("れきし", previous.decision("科学", LamiSupertonicJapaneseText.nativeInput("科学"))?.nativeText)
                    store.revoke(correctedId)
                    val undone = SpeechQualitySnapshot(fingerprint, SpeechQualityStore(directory).read().rules)
                    assertNull(undone.decision("科学", LamiSupertonicJapaneseText.nativeInput("科学")))
                    render("undone_builtin_reading", "科学", undone, "科学")
                    report.put("old_reply_snapshot_preserved", true).put("held_out_contexts", 2)
                        .put("unrelated_control_contexts", 1).put("persisted_and_undone", true)
                } finally { voice.close() }
            }
        }
    }

    @Test fun ordinaryRuntimeRecordsSpeechAndUsesTheNextReplyCorrection() = runBlocking<Unit> {
        probe("runtime") { directory, report ->
            val preferences = SettingsPreferences(context)
            val oldVoice = preferences.ttsVoiceModelIdFlow.first()
            preferences.setTtsVoiceModelId(LamiSupertonicNpuBundle.CPU_MODEL_ID)
            val runtime = SpeechQualityRuntime.initialize(context)
            withTimeout(10_000) { while (!runtime.supported) delay(25) }
            val priority = runtime.priority()
            val store = runtime.store
            val wasEnabled = store.readRequired().enabled
            runtime.setCollectionEnabled(true)
            runtime.refresh()
            runtime.recorder.flush()
            val lastUnderruns = java.util.concurrent.atomic.AtomicInteger(-1)
            val model = supertonicAuditionModels(context, normalChatPlayback = true, preparedPhraseCacheEnabled = true)
                .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
            val engine = LamiChatModelVoiceEngine(context, model.id,
                fallback = { error("Ordinary runtime must not fall back") }, resolveModel = { model },
                readAheadCompleteReply = true,
                playPcm = { chunks, started -> playVoicePcm(chunks, started, output = null,
                    onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) }, onTrackDrained = {
                        lastUnderruns.set(it.underrunCount)
                        report.put("latest_playback", JSONObject().put("underruns", it.underrunCount)
                            .put("capture_present", SpeechQualityCapture.current() != null)
                            .put("offered_parts", SpeechQualityCapture.current()?.offeredCount()))
                    }) })
            val rows = JSONArray()
            val attempts = JSONArray()
            report.put("cases", rows).put("attempts", attempts).put("default_capture_factory", true)
            val initialRecorded = store.read().recorded
            var readingId: String? = null
            try {
                SpeechQualityRecognizer(context) { true }.use { recognizer ->
                    suspend fun speak(stage: String, expected: String) {
                        repeat(3) { attempt ->
                            val before = store.read()
                            lastUnderruns.set(-1)
                            engine.speak("科学")
                            withTimeout(45_000) {
                                while (store.read().let { it.recorded <= before.recorded && it.cancelled <= before.cancelled }) delay(25)
                            }
                            runtime.recorder.flush()
                            val after = store.read()
                            attempts.put(JSONObject().put("stage", stage).put("attempt", attempt + 1)
                                .put("underruns", lastUnderruns.get()).put("recorded", after.recorded - before.recorded)
                                .put("excluded", after.cancelled - before.cancelled))
                            if (after.recorded == before.recorded) {
                                assertTrue("Only an observed AudioTrack underrun justifies excluding this completed playback", lastUnderruns.get() > 0)
                                return@repeat
                            }
                            val task = after.tasks.filter { it.confirmed && it.source == "科学" }.maxBy { it.createdAt }
                            val pcm = SpeechQualityAudio.read(store.audioDirectory.resolve(checkNotNull(task.pcm)))
                            val transcript = recognizer.recognize(pcm)
                            rows.put(JSONObject().put("stage", stage).put("source", task.source).put("native_input", task.nativeText)
                                .put("recognized", transcript).put("applied_rule", task.appliedRule)
                                .put("expected_reading", task.expected).put("captured_frames", pcm.size))
                            SpeechQualityAudio.write(directory.resolve("$stage.pcm"), pcm)
                            assertEquals(SpeechQualityReading.reading(expected), SpeechQualityReading.reading(transcript, strict = false))
                            if (stage == "next_reply") assertEquals(SpeechQualityReading.reading(expected), task.expected)
                            return
                        }
                        error("Three ordinary playbacks were excluded; inspect the recorded underrun evidence")
                    }
                    speak("before", "科学")
                    // A controlled alternative proves that both the next-reply snapshot and warm audio change.
                    readingId = store.addUserReading("科学", "れきし")
                    runtime.refresh()
                    speak("next_reply", "歴史")
                    store.revoke(checkNotNull(readingId)); readingId = null
                    runtime.refresh()
                    speak("undone", "科学")
                    val recorded = store.read().recorded - initialRecorded
                    assertEquals(3, recorded)
                    report.put("ordinary_recorded_delta", recorded).put("next_reply_and_undo_verified", true)
                }
            } finally {
                engine.shutdownAndAwait()
                readingId?.let(store::revoke)
                runtime.setCollectionEnabled(wasEnabled)
                preferences.setTtsVoiceModelId(oldVoice)
                priority.close()
                withTimeout(10_000) { while (runtime.supported != ("supertonic3" in oldVoice && "light5" in oldVoice)) delay(25) }
                SpeechQualityJobs.stop(context)
            }
        }
    }

    @Test fun measuresWhetherOrdinaryInspectionAcceptsKnownMissingOrWrongSounds() = runBlocking<Unit> {
        probe("omissions") { directory, report ->
            val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
            val voice = supertonicAuditionModels(context, numThreads = 1, preparedPhraseCacheEnabled = false,
                generationStepsOverride = 7, useUniDic = false)
                .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }.open()
            val rows = JSONArray()
            report.put("cases", rows).put("fault", "controlled_synthesis_input")
            val controls = listOf("よろしければ" to "よろしけれ", "描写" to "りょうしゃ", "科学" to "れきし",
                "科学" to "かがく", "よろしければ" to "よろしければ")
            SpeechQualityRecognizer(context) { true }.use { recognizer ->
                SpeechQualityPhonemeRecognizer(context) { true }.use { phones ->
                    try {
                        for ((index, pair) in controls.withIndex()) {
                            val (source, spoken) = pair
                            val pcm = voice.synthesize(spoken)
                            val transcript = recognizer.recognize(pcm)
                            val recognizedPhones = phones.recognize(pcm)
                            val expected = checkNotNull(SpeechQualityReading.reading(source))
                            val reference = checkNotNull(SpeechQualityPhonemes.expected(expected, SpeechQualityReading.kana(source)))
                            val row = JSONObject().put("source", source).put("synthesis_input", spoken)
                                .put("known_wrong_input", index < 3).put("transcript", transcript)
                                .put("asr_reading_matches", SpeechQualityReading.reading(transcript, strict = false) == expected)
                                .put("expected_phones", reference).put("actual_phones", recognizedPhones.phones)
                                .put("phone_confidence", recognizedPhones.confidence.toDouble())
                                .put("phone_weakest", recognizedPhones.weakest.toDouble())
                                .put("phones_match", SpeechQualityPhonemes.matches(reference, recognizedPhones.phones))
                                .put("phone_difference", SpeechQualityPhonemes.differences(reference, recognizedPhones.phones))
                            rows.put(row)
                            val store = SpeechQualityStore(directory.resolve("control-$index"))
                            store.setCollectionEnabled(true)
                            store.adoptFingerprint(fingerprint)
                            val id = speechQualityHash("controlled-omission-$index")
                            store.enqueue(SpeechQualityTask(id, fingerprint, source, spoken, 7, true, null, "$id.pcm",
                                "controlled-omission", System.currentTimeMillis(), captureId = id, evidenceFingerprint = fingerprint), pcm)
                            SpeechQualityAuditor(context, store, { true }).run(maxTasks = 1, seed = false)
                            val inspected = store.read()
                            row.put("ordinary_verified", inspected.checked > 0).put("original_checked", inspected.originalChecked)
                                .put("pending", inspected.tasks.size).put("error", inspected.lastError)
                                .put("events", JSONArray(inspected.events.map { JSONObject().put("action", it.action).put("detail", it.detail) }))
                            instrumentation.sendStatus(0, Bundle().apply { putString("continual_omission_case", row.toString()) })
                            assertEquals("", inspected.lastError)
                        }
                    } finally { voice.close() }
                }
            }
            val wrongApproved = (0 until rows.length()).count {
                rows.getJSONObject(it).getBoolean("known_wrong_input") && rows.getJSONObject(it).getBoolean("ordinary_verified") }
            val correctVerified = (0 until rows.length()).count {
                !rows.getJSONObject(it).getBoolean("known_wrong_input") && rows.getJSONObject(it).getBoolean("ordinary_verified") }
            report.put("known_wrong_approved", wrongApproved).put("correct_controls_verified", correctVerified)
            assertEquals("Known missing/wrong sounds must not be approved", 0, wrongApproved)
            assertEquals("Independent checking must still accept the correct controls", 2, correctVerified)
        }
    }

    @Test fun aRealMidSpeechSupplyGapStillExcludesTheRecording() = runBlocking<Unit> {
        probe("real-gap") { directory, report ->
            val store = SpeechQualityStore(directory)
            store.setCollectionEnabled(true)
            val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
            store.adoptFingerprint(fingerprint)
            val samples = FloatArray(9_600) { (.1 * kotlin.math.sin(2 * Math.PI * 440 * it / 24_000)).toFloat() }
            var underruns = -1
            SpeechQualityRecorder(store).use { recorder ->
                recorder.flush()
                val capture = recorder.capture(SpeechQualitySnapshot(fingerprint, emptyList()), store.read().recordingGeneration)
                capture.offer("科学", LamiSupertonicJapaneseText.nativeInput("科学"), 5, true,
                    ChatReplyPacing.prepare("科学", listOf(samples)))
                try {
                    coroutineScope {
                        val chunks = Channel<FloatArray>(1)
                        val feeder = launch {
                            chunks.send(samples.copyOfRange(0, 4_800))
                            delay(600) // 200 ms of audio, then a deliberate gap before the second half.
                            chunks.send(samples.copyOfRange(4_800, samples.size))
                            chunks.close()
                        }
                        try {
                            withContext(capture) {
                                playVoicePcm(chunks, CompletableDeferred(), output = null,
                                    onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) },
                                    onTrackDrained = { underruns = it.underrunCount })
                            }
                        } finally { feeder.cancel(); chunks.cancel() }
                    }
                    capture.markComplete()
                } finally { capture.finish() }
                recorder.flush()
                val state = store.read()
                report.put("controlled_supply_delay_ms", 600).put("first_audio_ms", 200).put("underruns", underruns)
                    .put("recorded", state.recorded).put("excluded", state.cancelled).put("pending", state.tasks.size)
                assertTrue("A real mid-speech gap must remain visible", underruns > 0)
                assertEquals(0, state.recorded)
                assertEquals(1, state.cancelled)
                assertTrue(state.tasks.isEmpty())
            }
        }
    }

    /** Leaves a real periodic job for the host to inspect with `cmd jobscheduler run -s`. */
    @Test fun stagesPeriodicChargingAuditInTheIsolatedApplication() = runBlocking<Unit> {
        probe("periodic", foreground = false) { directory, report ->
            val scheduler = context.getSystemService(JobScheduler::class.java)
            scheduler.cancel(SpeechQualityJobs.PERIODIC)
            val store = SpeechQualityStore.production(context)
            val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
            store.adoptFingerprint(fingerprint)
            store.update { state ->
                state.enabled = true; state.supportedVoice = true
                state.rules.removeAll { it.origin == "auto" && it.source == "こんにちは" }
            }
            val previousImproved = store.read().improved
            val source = "こんにちは"
            val baseline = LamiSupertonicJapaneseText.nativeInput(source)
            val id = speechQualityHash("periodic-controlled-reading" + fingerprint)
            // Keep this one control independent of accumulated corpus probes. Resume the same
            // task within this model version, but never relabel old-model PCM as fresh evidence.
            store.update { it.tasks.removeAll { task -> task.id != id } }
            val badVoice = supertonicAuditionModels(context, numThreads = 1, preparedPhraseCacheEnabled = false,
                generationStepsOverride = 5, useUniDic = false)
                .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }.open()
            val wrong = try { badVoice.synthesize("こんばんは") } finally { badVoice.close() }
            SpeechQualityAudio.write(directory.resolve("controlled-before.pcm"), wrong)
            // Substitute an incorrect acoustic output while retaining the REAL frontend input.
            // The learned rule must therefore match the next ordinary synthesis request.
            store.enqueue(SpeechQualityTask(id, fingerprint, source, baseline, 5, true, null, null,
                "periodic-controlled-acoustic-output", System.currentTimeMillis(), captureId = id,
                evidenceFingerprint = fingerprint), wrong)
            report.put("source", source).put("baseline_native", baseline).put("controlled_spoken_input", "こんばんは")
                .put("controlled_saved_pcm", true).put("before_samples", wrong.size).put("isolated_queue", true)
            val previousRun = store.read().lastRun
            val systemIdleControl = InstrumentationRegistry.getArguments().getString("requireSystemIdle") == "true"
            if (systemIdleControl) {
                // Historical policy, retained only as a negative scheduling control.
                assertEquals(JobScheduler.RESULT_SUCCESS, scheduler.schedule(JobInfo.Builder(SpeechQualityJobs.PERIODIC,
                    ComponentName(context, SpeechQualityJobService::class.java)).setRequiresCharging(true)
                    .setRequiresDeviceIdle(true).setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true).setPeriodic(15 * 60_000L)
                    .setPersisted(true).build()))
            } else SpeechQualityJobs.schedule(context)
            val job = checkNotNull(scheduler.getPendingJob(SpeechQualityJobs.PERIODIC))
            assertTrue(job.isRequireCharging)
            assertEquals(systemIdleControl, job.isRequireDeviceIdle)
            report.put("job_id", job.id).put("requires_charging", job.isRequireCharging)
                .put("requires_device_idle", job.isRequireDeviceIdle).put("interval_ms", job.intervalMillis)
                .put("pending", store.read().tasks.size).put("store", store.directory.path)
                .put("system_idle_is_historical_control", systemIdleControl)
            instrumentation.sendStatus(0, Bundle().apply { putString("continual_periodic_staged", report.toString()) })
            if (InstrumentationRegistry.getArguments().getString("waitForCompletion") == "true") {
                // Finishing instrumentation force-stops the target. Keep it alive while the host
                // requests a constraints-respecting run, so teardown cannot invalidate the result.
                val finished = withTimeout(150_000) {
                    while (true) {
                        val state = store.read()
                        if (state.lastRun > previousRun && state.runningUntil == 0L) return@withTimeout state
                        delay(100)
                    }
                    @Suppress("UNREACHABLE_CODE") error("Unreachable")
                }
                report.put("finished_checked", finished.checked).put("finished_improved", finished.improved)
                    .put("finished_deferred", finished.deferred).put("finished_error", finished.lastError)
                    .put("new_improvements", finished.improved - previousImproved)
                assertEquals("", finished.lastError)
                assertTrue("The controlled bad reading must be corrected by the actual periodic service", finished.improved > previousImproved)
                val rule = finished.rules.single { it.active && it.origin == "auto" && it.fingerprint == fingerprint &&
                    it.source == source && it.baselineNative == baseline }
                val snapshot = SpeechQualitySnapshot(fingerprint, SpeechQualityStore.production(context).read().rules)
                val completed = CompletableDeferred<SpeechQualityCapture>()
                val foreground = QwenBenchmarkForeground.launch(context)
                val model = supertonicAuditionModels(context, normalChatPlayback = true, preparedPhraseCacheEnabled = true)
                    .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
                val engine = LamiChatModelVoiceEngine(context, model.id,
                    fallback = { error("Automatic correction must use the local voice") }, resolveModel = { model },
                    readAheadCompleteReply = true,
                    playPcm = { chunks, started -> playVoicePcm(chunks, started, output = null,
                        onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) }, onTrackDrained = {}) },
                    captureFactory = { _, _ -> SpeechQualityCapture(snapshot, true, onComplete = { completed.complete(it) }) })
                try {
                    engine.speak(source)
                    val part = withTimeout(45_000) { completed.await() }.selected().single()
                    assertEquals("Ordinary playback must actually select the persisted automatic rule", rule.id, part.ruleId)
                    assertEquals(rule.profile.steps, part.steps)
                    val pcm = requireNotNull(part.pcm).qualitySamples()
                    val transcript = SpeechQualityRecognizer(context) { true }.use { it.recognize(pcm) }
                    assertEquals(SpeechQualityReading.reading(source), SpeechQualityReading.reading(transcript, strict = false))
                    SpeechQualityAudio.write(directory.resolve("automatic-next-playback.pcm"), pcm)
                    report.put("serving_rule_id", part.ruleId).put("serving_steps", part.steps)
                        .put("next_playback_recognized", transcript).put("automatic_next_playback_verified", true)
                } finally { engine.shutdownAndAwait(); foreground.close() }
            }
        }
    }
}
