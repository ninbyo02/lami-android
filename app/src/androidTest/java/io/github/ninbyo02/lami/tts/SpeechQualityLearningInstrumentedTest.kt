package io.github.ninbyo02.lami.tts

import android.app.job.JobScheduler
import android.app.ActivityManager
import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in, silent checks in an isolated dictionary. Never writes ordinary settings/chat data. */
class SpeechQualityLearningInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private fun directory(suffix: String): File {
        assumeTrue(InstrumentationRegistry.getArguments().getString("speechQualityLearning") == "true")
        return context.filesDir.resolve("diagnostics/speech-quality-test-$suffix-${System.currentTimeMillis()}").also { check(it.mkdirs()) }
    }

    private fun report(directory: File, report: JSONObject) {
        directory.resolve("report.json").writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("speech_quality_report", report.put("directory", directory.path).toString()) })
    }

    @Test fun completedMutedPlaybackIsRecordedAndWarmCacheHonorsCorrectionAndUndo() = runBlocking<Unit> {
        val directory = directory("playback")
        val foreground = QwenBenchmarkForeground.launch(context)
        val report = JSONObject()
        try {
            withContext(Dispatchers.IO) {
                val store = SpeechQualityStore(directory)
                store.setCollectionEnabled(true)
                val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
                store.adoptFingerprint(fingerprint)
                val completed = CompletableDeferred<SpeechQualityCapture>()
                val model = supertonicAuditionModels(context, normalChatPlayback = true, preparedPhraseCacheEnabled = true)
                    .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
                val engine = LamiChatModelVoiceEngine(context, model.id,
                    fallback = { error("Local TTS must not fall back in this check") }, resolveModel = { model },
                    readAheadCompleteReply = true,
                    playPcm = { chunks, started -> playVoicePcm(chunks, started, output = null,
                        onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) }, onTrackDrained = {}) },
                    captureFactory = { _, _ -> SpeechQualityCapture(SpeechQualitySnapshot(fingerprint, emptyList()), true,
                        onComplete = { completed.complete(it) }) })
                try {
                    engine.speak("こんにちは。")
                    val capture = withTimeout(45_000) { completed.await() }
                    store.record(capture)
                    assertEquals(1, store.read().tasks.size)
                    report.put("completed_playback_captured", true)
                } finally { engine.shutdownAndAwait() }

                SpeechQualityRecognizer(context) { true }.use { recognizer ->
                    val task = store.read().tasks.single()
                    val recognized = recognizer.recognize(SpeechQualityAudio.read(store.audioDirectory.resolve(task.pcm!!)))
                    report.put("completed_playback_recognized", recognized)
                    assertEquals(SpeechQualityReading.reading(task.source), SpeechQualityReading.reading(recognized, strict = false))

                    val session = model.open()
                    val rows = JSONArray()
                    try {
                        session.prewarm()
                        val source = LamiSupertonicJapaneseText.split("科学").single()
                        val baseline = LamiSupertonicJapaneseText.nativeInput(source)
                        suspend fun render(name: String, snapshot: SpeechQualitySnapshot): String {
                            val blocks = mutableListOf<FloatArray>()
                            val capture = SpeechQualityCapture(snapshot, false, {})
                            withContext(capture) { session.streamReply(flowOf(source)) { blocks += it.copyOf() } }
                            val pcm = FloatArray(blocks.sumOf { it.size }); var offset = 0
                            for (block in blocks) { block.copyInto(pcm, offset); offset += block.size }
                            SpeechQualityAudio.write(directory.resolve("$name.pcm"), pcm)
                            val text = recognizer.recognize(pcm)
                            rows.put(JSONObject().put("name", name).put("text", text).put("samples", pcm.size))
                            return text
                        }
                        val empty = SpeechQualitySnapshot(fingerprint, emptyList())
                        val before = render("before", empty)
                        // Deliberately different, explicit test reading proves that cached PCM is not reused.
                        val rule = SpeechQualityRule("test-manual", fingerprint, source, baseline, SpeechQualityProfile("れきし", 7),
                            "user", System.currentTimeMillis(), listOf(source), listOf(baseline))
                        val frozen = SpeechQualitySnapshot(fingerprint, listOf(rule))
                        val changed = render("corrected", frozen)
                        val restored = render("restored", empty)
                        report.put("cache_cases", rows)
                        assertEquals(SpeechQualityReading.reading("科学"), SpeechQualityReading.reading(before, strict = false))
                        assertEquals(SpeechQualityReading.reading("歴史"), SpeechQualityReading.reading(changed, strict = false))
                        assertEquals(SpeechQualityReading.reading("科学"), SpeechQualityReading.reading(restored, strict = false))
                        assertEquals("れきし", frozen.decision(source, baseline)?.nativeText)
                    } finally { session.close() }
                }
            }
            report.put("passed", true)
        } finally { report(directory, report); foreground.close() }
    }

    @Test fun diagnosesCandidateReadingsAndWaveformGuards() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("speechQualityProbe") == "true")
        val directory = directory("candidates")
        val foreground = QwenBenchmarkForeground.launch(context)
        val rows = JSONArray()
        try {
            withContext(Dispatchers.IO) {
                val sessions = mutableMapOf<Int, LamiResidentPcmSession>()
                SpeechQualityRecognizer(context) { true }.use { recognizer ->
                    try {
                        suspend fun render(source: String, input: String, steps: Int): Pair<SpeechQualityWave, Long> {
                            val session = sessions.getOrPut(steps) {
                                supertonicAuditionModels(context, normalChatPlayback = true, numThreads = 1,
                                    preparedPhraseCacheEnabled = false, generationStepsOverride = steps,
                                    speechProsodyOverride = SupertonicPhraseProsody(1f, 1f, steps), useUniDic = false)
                                    .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }.open()
                            }
                            val blocks = mutableListOf<FloatArray>(); val started = SystemClock.elapsedRealtime()
                            session.stream(input) { blocks += it.copyOf() }
                            val millis = SystemClock.elapsedRealtime() - started
                            val pcm = ChatReplyPacing.prepare(source, blocks).qualitySamples()
                            val text = recognizer.recognize(pcm); val wave = SpeechQualityWave.inspect(pcm)
                            SpeechQualityAudio.write(directory.resolve("case-${rows.length()}.pcm"), pcm)
                            rows.put(JSONObject().put("source", source).put("input", input).put("steps", steps).put("recognized", text)
                                .put("reading", SpeechQualityReading.reading(text, strict = false)).put("expected", SpeechQualityReading.reading(source))
                                .put("frames", wave.frames).put("pitch", wave.pitch).put("rms", wave.rms).put("clip", wave.clipped)
                                .put("quiet", wave.internalQuietMs).put("healthy", wave.healthy).put("millis", millis))
                            instrumentation.sendStatus(0, Bundle().apply { putString("speech_quality_probe", rows.getJSONObject(rows.length() - 1).toString()) })
                            return wave to millis
                        }
                        for ((source, bad) in listOf("こんにちは" to "こんばんは", "描写" to "ぎょうしゃ")) {
                            val (baseline, _) = render(source, bad, 5)
                            val task = SpeechQualityTask("probe", "probe", source, bad, 5, true, null, null, "probe", 0)
                            for (candidate in SpeechQualityPolicy.candidates(task).filter {
                                SpeechQualityReading.reading(it.nativeText, strict = false) == SpeechQualityReading.reading(source)
                            }) {
                                for (native in listOf(candidate.nativeText, candidate.nativeText + "。", "「${candidate.nativeText}」")) {
                                    val (wave, _) = render(source, native, candidate.steps)
                                    rows.getJSONObject(rows.length() - 1).put("comparable", SpeechQualityPolicy.comparable(baseline, wave))
                                }
                            }
                        }
                    } finally { for (session in sessions.values) session.close() }
                }
            }
        } finally { report(directory, JSONObject().put("cases", rows)); foreground.close() }
    }

    @Test fun recordsEveryPhraseOfALongReplyThroughTheRealPlaybackAndPersistentRecorder() = runBlocking<Unit> {
        val directory = directory("full-coverage")
        val foreground = QwenBenchmarkForeground.launch(context)
        val report = JSONObject()
        try {
            withContext(Dispatchers.IO) {
                val store = SpeechQualityStore(directory)
                store.setCollectionEnabled(true)
                val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
                store.adoptFingerprint(fingerprint)
                val snapshot = SpeechQualitySnapshot(fingerprint, emptyList())
                val completed = CompletableDeferred<Boolean>()
                val observed = java.util.concurrent.atomic.AtomicReference<SpeechQualityCapture>()
                SpeechQualityRecorder(store).use { recorder ->
                    recorder.flush()
                    val model = supertonicAuditionModels(context, normalChatPlayback = true, preparedPhraseCacheEnabled = true)
                        .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
                    val text = "穏やかな声で自然な文章を丁寧に読み上げながら音声の抜けや言い間違いがないか最後まで確かめます。" +
                        "こんにちは。科学を学びます。歴史を調べます。メールを書きます。科学を学びます。知識を深めます。"
                    val expected = model.splitText(SpeechTextBuilder.build(text)).filter { it.isNotBlank() && !ChatReplyPacing.isComma(it) }
                    val engine = LamiChatModelVoiceEngine(context, model.id,
                        fallback = { error("Local full-reply check must not fall back") }, resolveModel = { model },
                        readAheadCompleteReply = true,
                        playPcm = { chunks, started -> playVoicePcm(chunks, started, output = null,
                            onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) }, onTrackDrained = {}) },
                        captureFactory = { _, _ -> recorder.capture(snapshot, store.read().recordingGeneration) { completed.complete(it) }.also(observed::set) })
                    try {
                        engine.speakForReply(-779061, text) {}
                        assertTrue("Actual AudioTrack must drain without underruns", withTimeout(90_000) { completed.await() })
                    } finally { engine.shutdownAndAwait() }
                    recorder.flush()
                    val saved = SpeechQualityStore(directory).read()
                    assertTrue(expected.size > 3)
                    assertEquals(expected, saved.tasks.map { it.source })
                    assertEquals(expected.size, observed.get().offeredCount())
                    assertEquals(expected.size, saved.recorded)
                    assertEquals(0, saved.notRecorded)
                    assertTrue(saved.tasks.all { it.confirmed && it.pcm != null })
                    val long = saved.tasks.first { it.source.length > 40 }
                    val pcm = SpeechQualityAudio.read(store.audioDirectory.resolve(long.pcm!!))
                    assertTrue("The saved real long phrase must exceed the old five-second limit", pcm.size > 24_000 * 5)
                    val duplicate = saved.tasks.groupBy { it.source }.values.first { it.size > 1 }
                    assertEquals(duplicate.size, duplicate.map { it.id }.distinct().size)
                    val transcript = SpeechQualityRecognizer(context) { true }.use { it.recognize(pcm) }
                    assertTrue("Offline recognizer must accept the entire long recording", transcript.isNotBlank())
                    assertEquals(SpeechQualityReading.reading(long.source), SpeechQualityReading.reading(transcript, strict = false))
                    SpeechQualityAudio.write(directory.resolve("long-observed.pcm"), pcm)
                    report.put("all_phrases", saved.recorded).put("expected_phrases", expected.size)
                        .put("long_source_characters", long.source.length).put("long_audio_ms", pcm.size * 1_000L / 24_000)
                        .put("long_source", long.source).put("long_recognized", transcript).put("duplicate_occurrences", duplicate.size)
                        .put("buffered_frames_after_flush", recorder.bufferedFrames()).put("not_recorded", saved.notRecorded)
                    SpeechQualityJobs.manual(context, directory.relativeTo(context.filesDir).path)
                    withTimeout(120_000) {
                        while (store.read().let { it.lastRun == 0L || it.runningUntil > 0 }) delay(250)
                    }
                    val inspected = store.read()
                    assertEquals("", inspected.lastError)
                    assertTrue("Every original recording must be inspected or under candidate validation",
                        inspected.tasks.none { it.candidate == 0 })
                    report.put("original_readings_matched", inspected.originalChecked).put("deferred", inspected.deferred)
                        .put("under_validation", inspected.tasks.size).put("uninspected", inspected.tasks.count { it.candidate == 0 })
                }
            }
            report.put("passed", true)
        } finally {
            context.getSystemService(JobScheduler::class.java).cancel(SpeechQualityJobs.MANUAL)
            report(directory, report); foreground.close()
        }
    }

    @Test fun remoteSilentJobValidatesLearnsPersistsAndUndoesAnIncorrectReading() = runBlocking<Unit> {
        val directory = directory("job")
        val foreground = QwenBenchmarkForeground.launch(context)
        val report = JSONObject()
        try {
            withContext(Dispatchers.IO) {
                val store = SpeechQualityStore(directory)
                store.setCollectionEnabled(true)
                val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
                store.adoptFingerprint(fingerprint)
                val id = speechQualityHash("intentional-incorrect-reading")
                // A controlled bad native input tests recovery; production pronunciation is untouched.
                store.enqueue(SpeechQualityTask(id, fingerprint, "こんにちは", "こんばんは", 5, true,
                    null, null, "diagnostic-fault", System.currentTimeMillis()))
                SpeechQualityJobs.manual(context, directory.relativeTo(context.filesDir).path)
                withTimeout(120_000) {
                    while (store.read().let { it.lastRun == 0L || it.runningUntil > 0 }) delay(250)
                }
                val saved = SpeechQualityStore(directory).read()
                report.put("checked", saved.checked).put("deferred", saved.deferred).put("improved", saved.improved)
                    .put("pending", saved.tasks.size).put("error", saved.lastError)
                    .put("events", JSONArray(saved.events.map { JSONObject().put("action", it.action).put("detail", it.detail) }))
                assertEquals("The native job must finish without an infrastructure error", "", saved.lastError)
                assertEquals("A wrong greeting should have a verified correction", 1, saved.improved)
                val rule = saved.rules.single { it.active && it.origin == "auto" }
                val snapshot = SpeechQualitySnapshot(fingerprint, saved.rules)
                assertNotNull(snapshot.decision("こんにちは", "こんばんは"))
                store.revoke(rule.id)
                assertNull(SpeechQualitySnapshot(fingerprint, store.read().rules).decision("こんにちは", "こんばんは"))
                assertNotNull("A reply already in progress retains its snapshot", snapshot.decision("こんにちは", "こんばんは"))
                report.put("persisted_and_undone", true)
                store.enqueue(SpeechQualityTask(speechQualityHash("cancel-test"), fingerprint, "こんにちは", "こんばんは", 5, true,
                    null, null, "cancel-test", System.currentTimeMillis()))
                SpeechQualityJobs.manual(context, directory.relativeTo(context.filesDir).path)
                withTimeout(15_000) { while (store.read().runningUntil <= System.currentTimeMillis()) delay(10) }
                val cancelledAt = SystemClock.elapsedRealtime()
                context.getSystemService(JobScheduler::class.java).cancel(SpeechQualityJobs.MANUAL)
                withTimeout(10_000) {
                    while (context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
                            .any { it.processName == "${context.packageName}:speech_quality" }) delay(20)
                }
                report.put("audit_cancel_ms", SystemClock.elapsedRealtime() - cancelledAt)
            }
            report.put("passed", true)
        } finally {
            context.getSystemService(JobScheduler::class.java).cancel(SpeechQualityJobs.MANUAL)
            report(directory, report); foreground.close()
        }
    }

    @Test fun savedReadingPreviewImmediatelyUsesTheLatestRuleAndInvalidatesWarmAudio() = runBlocking<Unit> {
        val directory = directory("preview")
        val foreground = QwenBenchmarkForeground.launch(context)
        val report = JSONObject()
        val blocks = java.util.Collections.synchronizedList(mutableListOf<FloatArray>())
        val controller = withContext(Dispatchers.Main.immediate) {
            SpeechQualityPreviewController(context, playPcm = { chunks, started ->
                kotlinx.coroutines.coroutineScope {
                    val tapped = kotlinx.coroutines.channels.Channel<FloatArray>(8)
                    val feed = launch {
                        try { for (pcm in chunks) { blocks += pcm.copyOf(); tapped.send(pcm) } }
                        finally { tapped.close() }
                    }
                    try {
                        playVoicePcm(tapped, started, output = null,
                            onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) }, onTrackDrained = {})
                    } finally { feed.cancel(); tapped.cancel() }
                }
            })
        }
        try {
            withContext(Dispatchers.IO) {
                val store = SpeechQualityStore(directory)
                store.setCollectionEnabled(true)
                val fingerprint = checkNotNull(SpeechQualityFingerprint.load(context, directory))
                store.adoptFingerprint(fingerprint)
                val cases = JSONArray()
                SpeechQualityRecognizer(context) { true }.use { recognizer ->
                    for ((kana, save) in listOf("こんにちは" to true, "れきし" to true, "こんにちは" to false)) {
                        if (save) store.addUserReading("Nature Remo", kana)
                        val saved = store.read()
                        val snapshot = if (save) SpeechQualitySnapshot(fingerprint, saved.rules)
                            else store.previewReading(fingerprint, "Nature Remo", kana)
                        blocks.clear()
                        withContext(Dispatchers.Main.immediate) { assertTrue(controller.play("Nature Remo", snapshot)) }
                        val result = withTimeout(30_000) {
                            controller.state.first { it.completed || it.error != null }
                        }
                        assertNull(result.error)
                        val pcm = FloatArray(blocks.sumOf { it.size }); var at = 0
                        for (part in blocks) { part.copyInto(pcm, at); at += part.size }
                        val text = recognizer.recognize(pcm)
                        val row = JSONObject().put("recognized", text).put("samples", pcm.size)
                        if (save) cases.put(row.put("saved_reading", kana))
                        else report.put("draft", row.put("draft_reading", kana))
                        assertEquals(SpeechQualityReading.reading(kana, strict = false), SpeechQualityReading.reading(text, strict = false))
                        assertEquals(saved, store.read())
                    }
                }
                assertTrue("Preview must not add training recordings", store.read().tasks.isEmpty())
                report.put("cases", cases).put("no_training_recordings", true).put("passed", true)
            }
        } finally {
            withContext(Dispatchers.Main.immediate) { controller.closeAndAwait() }
            report(directory, report); foreground.close()
        }
    }

    @Test fun missingPreviewModelShowsAnErrorWithoutSpeakingInAnotherVoice() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("speechQualityLearning") == "true")
        val controller = withContext(Dispatchers.Main.immediate) {
            SpeechQualityPreviewController(context, resolveModel = { null }, playPcm = { _, _ -> error("No audio expected") })
        }
        try {
            withContext(Dispatchers.Main.immediate) { controller.play("Nature Remo", SpeechQualitySnapshot.EMPTY) }
            val result = withTimeout(5_000) { controller.state.first { it.error != null } }
            assertFalse(result.audioStarted)
            assertTrue(result.error!!.isNotBlank())
        } finally { withContext(Dispatchers.Main.immediate) { controller.closeAndAwait() } }
    }
}
