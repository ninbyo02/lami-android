package io.github.ninbyo02.lami.tts

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit on-device replay of the production realtime voice; no LLM is simulated. */
class LamiQwenRealtimeInstrumentedTest {
    @Test
    fun retainsRealtimeAttemptDataOnlyAfterOptIn(): Unit = runBlocking {
        assumeTrue("Pass -e qwenRealtimePrivacy true",
            InstrumentationRegistry.getArguments().getString("qwenRealtimePrivacy") == "true")
        assumeTrue("Requires an arm64 Android device", "arm64-v8a" in Build.SUPPORTED_ABIS)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = withContext(Dispatchers.IO) { qwenAuditionModels(context).single { it.id == VOICE_ID } }
        assertNull(model.unavailableReason, model.unavailableReason)
        val session = model.open()
        val diagnostics = session as LamiQwenRealtimeDiagnostics
        fun attempt() = diagnostics.realtimeDiagnostics(includeAttempt = true)
        suspend fun speak() {
            var samples = 0
            withTimeout(180_000L) { session.stream(SHORT_TEXT) { samples += it.size } }
            assertTrue("Realtime synthesis must emit PCM", samples > 0)
        }
        try {
            speak()
            assertFalse(attempt().has("last_attempt_token_ids"))
            assertFalse(attempt().has("recent_attempt_timings"))

            diagnostics.setAttemptDiagnosticsEnabled(true)
            assertEquals("not_started", attempt().getString("last_attempt_status"))
            assertEquals(0, attempt().getJSONArray("last_attempt_token_ids").length())
            assertEquals(0, attempt().getJSONArray("recent_attempt_timings").length())
            speak()
            assertFalse(diagnostics.realtimeDiagnostics().has("last_attempt_token_ids"))
            val recorded = attempt()
            assertTrue(recorded.getJSONArray("last_attempt_token_ids").length() > 0)
            assertTrue(recorded.getJSONArray("last_attempt_codes").length() > 0)
            assertTrue(recorded.getJSONArray("recent_attempt_timings").length() > 0)

            diagnostics.setAttemptDiagnosticsEnabled(false)
            assertFalse(attempt().has("last_attempt_token_ids"))
            diagnostics.setAttemptDiagnosticsEnabled(true)
            assertEquals("not_started", attempt().getString("last_attempt_status"))
            assertEquals(0, attempt().getJSONArray("recent_attempt_timings").length())
        } finally {
            withContext(NonCancellable) { session.close() }
        }
        assertFalse(attempt().has("last_attempt_token_ids"))
    }

    @Test
    @Suppress("DEPRECATION")
    fun measuresRealtimeVoiceGenerationAndPlayback(): Unit = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val requestedMode = arguments.getString("qwenRealtime")
        assumeTrue("Pass -e qwenRealtime generation or playback", requestedMode != null)
        val mode = checkNotNull(requestedMode)
        require(mode == "generation" || mode == "playback")
        assumeTrue("Requires an arm64 Android device", "arm64-v8a" in Build.SUPPORTED_ABIS)
        val rounds = arguments.getString("qwenRealtimeRounds")?.toInt() ?: 2
        require(rounds in 1..5)
        val audible = arguments.getString("qwenRealtimeAudible") == "true"
        val requireContinuous = arguments.getString("qwenRealtimeRequireContinuous") == "true"
        val testCancellation = arguments.getString("qwenRealtimeCancel") == "true"
        val foregroundRequested = QwenBenchmarkForeground.requested(arguments, "qwenRealtimeForeground")
        val runtimeOptions = QwenBenchmarkRuntimeOptions.from(arguments, "qwenRealtime", allowSamplerOverride = true)
        val fixtures = fixtures(arguments)
        val context = instrumentation.targetContext
        val output = if (mode == "playback") {
            checkNotNull(context.getSystemService(AudioManager::class.java)
                .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }) {
                "Built-in speaker is unavailable"
            }
        } else null
        val directory = context.filesDir.resolve("diagnostics/qwen-realtime")
            .resolve("run-${System.currentTimeMillis()}")
        check(directory.mkdirs() || directory.isDirectory)
        val records = JSONArray()
        val metadata = JSONObject()
            .put("voice_id", VOICE_ID).put("mode", mode).put("audible", audible)
            .put("device", Build.MODEL).put("soc", Build.SOC_MODEL)
            .put("rounds", rounds).put("llm_included", false)
            .put("foreground_requested", foregroundRequested)
            .put("foreground_scope", if (foregroundRequested)
                QwenBenchmarkForeground.SCOPE
                else "No Activity launched by this test")
            .put("android_tts_fallback_available", false)
            .put("os_page_cache_flushed", false)
            .put("scope", "Direct production local-voice session; playback uses production playVoicePcm")
            .put("results", records)
        runtimeOptions.recordRequested(metadata)
        val power = context.getSystemService(PowerManager::class.java)
        val wake = power.newWakeLock(
            if (foregroundRequested) PowerManager.PARTIAL_WAKE_LOCK else PowerManager.SCREEN_DIM_WAKE_LOCK,
            "LAMI:QwenRealtimeTest")
        wake.acquire(25 * 60_000L)
        var session: LamiResidentPcmSession? = null
        var foreground: QwenBenchmarkForeground? = null
        var runtimeProperties: AutoCloseable? = null
        try {
            runtimeProperties = runtimeOptions.install()
            if (foregroundRequested) {
                foreground = QwenBenchmarkForeground.launch(context)
                metadata.put("foreground_activity_start", foreground.requireVisible())
            }
            withTimeout(20 * 60_000L) {
                val model = withContext(Dispatchers.IO) {
                    qwenAuditionModels(context).single { it.id == VOICE_ID }
                }
                assertNull(model.unavailableReason, model.unavailableReason)
                val active = model.open()
                session = active
                val diagnostics = active as? LamiQwenRealtimeDiagnostics
                assertNotNull("Realtime session must expose its actual backend counters", diagnostics)
                val telemetry = checkNotNull(diagnostics)
                metadata.put("scheduler_before_prewarm",
                    QwenBenchmarkForeground.schedulerSnapshot())
                val prepareStarted = SystemClock.elapsedRealtimeNanos()
                withTimeout(180_000) { active.prewarm() }
                val prewarmMs = elapsedMillis(prepareStarted)
                metadata.put("prewarm_ms", prewarmMs)
                    .put("prepared_backend", telemetry.realtimeDiagnostics())
                saveReport(directory, metadata)
                var ordinal = 0
                repeat(rounds) { round ->
                    for (fixture in fixtures) {
                        val observation = runAttempt(active, telemetry, fixture.text, mode, output, audible)
                        val row = observation.report
                            .put("round", round + 1).put("fixture", fixture.label)
                            .put("text", fixture.text).put("operation", "complete")
                            .put("session_phase", if (ordinal++ == 0) "first_stream_after_prewarm" else "resident")
                            .put("prewarm_ms", prewarmMs)
                        foreground?.let { activity ->
                            row.put("foreground_activity_after", activity.requireVisible())
                        }
                        if (ordinal == 1) row.put("load_plus_first_pcm_ms",
                            prewarmMs + row.getDouble("first_pcm_ms"))
                        record(directory, metadata, records, row, observation.samples,
                            "round-${round + 1}-${fixture.label}")
                        assertComplete(observation, mode, requireContinuous)
                    }
                }
                if (testCancellation) {
                    val stop = runAttempt(active, telemetry, CANCELLATION_TEXT, mode, output, audible,
                        stopAfterFirst = true)
                    stop.report.put("operation", "cancel").put("fixture", "cancel-long")
                    record(directory, metadata, records, stop.report, stop.samples, "cancel")
                    assertTrue("Cancellation must release the worker and track promptly",
                        stop.report.getDouble("cancel_join_ms") < 5_000)
                    assertTrue("The cancelled session must support a clean subsequent utterance",
                        active.canReuseAfterCancellation)
                    val resumed = runAttempt(active, telemetry, SHORT_TEXT, mode, output, audible)
                    resumed.report.put("operation", "resume").put("fixture", "resume-short")
                    record(directory, metadata, records, resumed.report, resumed.samples, "resume")
                    assertComplete(resumed, mode, requireContinuous)
                }
                metadata.put("passed", true)
            }
        } catch (failure: Throwable) {
            metadata.put("passed", false).put("failure", "${failure.javaClass.simpleName}: ${failure.message}")
            throw failure
        } finally {
            withContext(NonCancellable) {
                // Preserve the primary synthesis failure; best-effort diagnostics must not replace it.
                if (!metadata.optBoolean("passed", false)) {
                    runCatching {
                        (session as? LamiQwenRealtimeDiagnostics)?.realtimeDiagnostics(includeAttempt = true)
                    }.onSuccess { snapshot ->
                        if (snapshot != null) metadata.put("failure_diagnostics", snapshot)
                    }.onFailure { diagnosticFailure ->
                        metadata.put("failure_diagnostics_error",
                            "${diagnosticFailure.javaClass.simpleName}: ${diagnosticFailure.message}")
                    }
                }
                val wasSuccessful = metadata.optBoolean("passed")
                var cleanupFailure: Throwable? = null
                runCatching { withTimeout(60_000) { session?.close() } }
                    .onFailure { metadata.put("session_cleanup_failure", it.toString()); cleanupFailure = it }
                runCatching { foreground?.close() }
                    .onSuccess { metadata.put("foreground_activity_closed", foreground != null) }
                    .onFailure { metadata.put("foreground_cleanup_failure", it.toString()); cleanupFailure = cleanupFailure ?: it }
                runCatching { runtimeProperties?.close() }
                    .onFailure { metadata.put("runtime_property_cleanup_failure", it.toString()); cleanupFailure = cleanupFailure ?: it }
                if (cleanupFailure != null) metadata.put("passed", false)
                try {
                    saveReport(directory, metadata)
                } finally {
                    if (wake.isHeld) wake.release()
                }
                if (wasSuccessful && cleanupFailure != null) {
                    throw IllegalStateException("Realtime test cleanup failed", cleanupFailure)
                }
            }
        }
    }

    private suspend fun runAttempt(
        session: LamiResidentPcmSession,
        diagnostics: LamiQwenRealtimeDiagnostics,
        text: String,
        mode: String,
        output: AudioDeviceInfo?,
        audible: Boolean,
        stopAfterFirst: Boolean = false,
    ): Observation = withTimeout(180_000) {
        diagnostics.setAttemptDiagnosticsEnabled(true)
        val before = diagnostics.realtimeDiagnostics()
        val anchorNs = SystemClock.elapsedRealtimeNanos()
        val anchorMs = SystemClock.elapsedRealtime()
        val trace = LiveConversationTtsTrace(anchorMs)
        val firstPcm = CompletableDeferred<Unit>()
        val audioStarted = CompletableDeferred<Long>()
        val firstNs = AtomicLong(0)
        val generatedNs = AtomicLong(0)
        var firstEosSegments: Long? = null
        var underruns: Int? = null
        var routedType: Int? = null
        var playedFrames: Long? = null
        var cancelJoinMs: Double? = null
        var streamCompleted = false
        var cancelledActiveGeneration = false
        var cancelledActivePlayback = false
        val parts = mutableListOf<FloatArray>()
        val arrivals = mutableListOf<Double>()
        coroutineScope {
            val queue = Channel<FloatArray>(4)
            val producer = async(Dispatchers.Default + trace) {
                try {
                    session.stream(text) { samples ->
                        require(samples.isNotEmpty() && samples.size % SAMPLES_PER_FRAME == 0)
                        require(samples.all { it.isFinite() && it in -1f..1f })
                        val now = SystemClock.elapsedRealtimeNanos()
                        if (firstNs.compareAndSet(0, now)) {
                            firstEosSegments = diagnostics.realtimeDiagnostics().optLong("eos_segments")
                            firstPcm.complete(Unit)
                        }
                        val owned = samples.copyOf()
                        parts += owned
                        arrivals += (now - anchorNs) / 1e6
                        queue.send(owned)
                    }
                    generatedNs.set(SystemClock.elapsedRealtimeNanos())
                    streamCompleted = true
                } finally {
                    queue.close()
                }
            }
            val consumer = async(Dispatchers.IO + trace) {
                if (mode == "playback") {
                    playVoicePcm(queue, audioStarted, output,
                        onTrackReady = { track ->
                            // Mute this test's AudioTrack only; never change system volume.
                            check(track.setVolume(if (audible) 1f else 0f) == AudioTrack.SUCCESS)
                        },
                        onTrackDrained = { track ->
                            underruns = track.underrunCount
                            routedType = track.routedDevice?.type
                            playedFrames = track.playbackHeadPosition.toUInt().toLong()
                        })
                } else {
                    for (ignored in queue) { /* Unthrottled generation sink. */ }
                }
            }
            try {
                if (stopAfterFirst) {
                    firstPcm.await()
                    if (mode == "playback") audioStarted.await()
                    delay(100)
                    cancelledActiveGeneration = producer.isActive
                    cancelledActivePlayback = mode == "playback" && consumer.isActive
                    check(cancelledActiveGeneration || cancelledActivePlayback) {
                        "The cancellation fixture completed before cancellation was requested"
                    }
                    val stopping = SystemClock.elapsedRealtimeNanos()
                    session.cancel()
                    producer.cancelAndJoin()
                    queue.cancel()
                    consumer.cancelAndJoin()
                    cancelJoinMs = elapsedMillis(stopping)
                } else {
                    producer.await()
                    consumer.await()
                }
            } finally {
                withContext(NonCancellable) {
                    producer.cancelAndJoin()
                    consumer.cancelAndJoin()
                    queue.cancel()
                }
            }
        }
        val endMs = elapsedMillis(anchorNs)
        val after = diagnostics.realtimeDiagnostics(includeAttempt = true)
        val samples = FloatArray(parts.sumOf { it.size })
        var cursor = 0
        for (part in parts) {
            part.copyInto(samples, cursor)
            cursor += part.size
        }
        val frameDelta = delta(before, after, "codec_frames")
        val segmentDelta = delta(before, after, "completed_segments")
        val eosDelta = delta(before, after, "eos_segments")
        val durationSeconds = samples.size.toDouble() / SAMPLE_RATE
        val generationMs = generatedNs.get().takeIf { it > 0 }?.let { (it - anchorNs) / 1e6 }
        val firstMs = firstNs.get().takeIf { it > 0 }?.let { (it - anchorNs) / 1e6 }
        val row = JSONObject()
            .put("mode", mode).put("stream_completed", streamCompleted)
            .put("first_pcm_ms", firstMs ?: JSONObject.NULL)
            .put("generation_complete_ms", generationMs ?: JSONObject.NULL)
            .put("generation_rtf", generationMs?.let { it / (durationSeconds * 1_000) } ?: JSONObject.NULL)
            .put("generation_timing_scope", if (mode == "playback") "includes bounded playback backpressure" else "unthrottled PCM sink")
            .put("end_ms", endMs).put("samples", samples.size).put("audio_seconds", durationSeconds)
            .put("peak", samples.maxOfOrNull { abs(it) } ?: 0f)
            .put("pcm_chunks", parts.size).put("chunk_samples", JSONArray(parts.map { it.size }))
            .put("chunk_arrival_ms", JSONArray(arrivals))
            .put("codec_frames", frameDelta).put("completed_segments", segmentDelta).put("eos_segments", eosDelta)
            .put("waveform_samples", delta(before, after, "waveform_samples"))
            .put("full_decoder_fallbacks", delta(before, after, "full_decoder_fallbacks"))
            .put("first_pcm_before_first_eos",
                firstEosSegments?.let { it == before.optLong("eos_segments") } ?: false)
            .put("first_pcm_before_all_eos",
                firstEosSegments?.let { it < after.optLong("eos_segments") } ?: false)
            .put("audio_track_start_ms",
                if (audioStarted.isCompleted && !audioStarted.isCancelled) audioStarted.await() - anchorMs else JSONObject.NULL)
            .put("underruns", underruns ?: JSONObject.NULL)
            .put("routed_output_type", routedType ?: JSONObject.NULL)
            .put("played_frames", playedFrames ?: JSONObject.NULL)
            .put("cancel_join_ms", cancelJoinMs ?: JSONObject.NULL)
            .put("cancelled_active_generation", cancelledActiveGeneration)
            .put("cancelled_active_playback", cancelledActivePlayback)
            .put("backend_before", before).put("backend_after", after)
            .put("audible", audible).put("llm_included", false)
            .put("android_tts_fallback_available", false)
        Observation(row, samples)
    }

    private fun assertComplete(observation: Observation, mode: String, requireContinuous: Boolean) {
        val row = observation.report
        assertTrue("Session must complete successfully: $row", row.getBoolean("stream_completed"))
        assertTrue("No PCM was emitted", observation.samples.isNotEmpty())
        assertTrue("PCM must be finite and bounded", observation.samples.all { it.isFinite() && it in -1f..1f })
        assertTrue("PCM must contain actual audio", row.getDouble("peak") > 0.00001)
        assertTrue("At least one segment must reach EOS", row.getLong("eos_segments") > 0)
        val chunkSamples = row.getJSONArray("chunk_samples")
        assertTrue("Every incremental callback must contain at most 8 codec frames",
            (0 until chunkSamples.length()).all { chunkSamples.getInt(it) in SAMPLES_PER_FRAME..8 * SAMPLES_PER_FRAME })
        if (row.getLong("codec_frames") > 8) assertTrue("Long utterances must emit multiple PCM chunks", chunkSamples.length() > 1)
        assertEquals("Every completed segment must reach EOS",
            row.getLong("completed_segments"), row.getLong("eos_segments"))
        assertEquals("PCM count must match actual emitted full16 codec frames",
            row.getLong("codec_frames") * SAMPLES_PER_FRAME, observation.samples.size.toLong())
        assertEquals("All emitted samples must come from incremental waveform decoding",
            row.getLong("waveform_samples"), observation.samples.size.toLong())
        assertEquals("Realtime test must not fall back to a full decoder", 0L, row.getLong("full_decoder_fallbacks"))
        assertEquals(16, row.getJSONObject("backend_after").getInt("codebooks"))
        assertEquals("native_adaptive64_128_256", row.getJSONObject("backend_after").getString("backend"))
        if (mode == "playback") {
            assertTrue("Production AudioTrack must drain", !row.isNull("underruns"))
            assertEquals("AudioTrack must route to the built-in speaker",
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, row.getInt("routed_output_type"))
            assertTrue("Playback head must cover all PCM",
                row.getLong("played_frames") >= observation.samples.size)
            if (requireContinuous) assertEquals("Playback underruns", 0, row.getInt("underruns"))
        }
    }

    private fun record(
        directory: File,
        metadata: JSONObject,
        records: JSONArray,
        row: JSONObject,
        samples: FloatArray,
        label: String,
    ) {
        val wav = directory.resolve("$label.wav")
        writeWav(wav, samples)
        row.put("wav", wav.absolutePath)
        records.put(row)
        saveReport(directory, metadata)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("qwen_realtime", row.toString())
        })
    }

    private fun fixtures(arguments: Bundle): List<Fixture> {
        arguments.getString("qwenRealtimeTextsJson")?.let { encoded ->
            val values = JSONArray(encoded)
            require(values.length() in 1..8)
            return (0 until values.length()).map { Fixture("custom-$it", values.getString(it)) }
                .also { require(it.all { fixture -> fixture.text.isNotBlank() && fixture.text.length <= 600 }) }
        }
        arguments.getString("qwenRealtimeText")?.let {
            require(it.isNotBlank() && it.length <= 600)
            return listOf(Fixture("custom", it))
        }
        return listOf(Fixture("short", SHORT_TEXT), Fixture("multiple-sentences",
            "散歩に備えて、動きやすい服装と靴を選びましょう。水筒やタオルも忘れずに持参してください。"))
    }

    private fun writeWav(file: File, samples: FloatArray) {
        val bytes = samples.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + bytes)
            .put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
            .putShort(1).putShort(1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2)
            .putShort(2).putShort(16).put("data".toByteArray(Charsets.US_ASCII)).putInt(bytes)
        file.outputStream().buffered().use { stream ->
            stream.write(header.array())
            val block = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in samples) {
                block.putShort((sample.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
                if (!block.hasRemaining()) {
                    stream.write(block.array())
                    block.clear()
                }
            }
            if (block.position() > 0) stream.write(block.array(), 0, block.position())
        }
    }

    private fun saveReport(directory: File, report: JSONObject) {
        directory.resolve("report.json").writeText(report.toString(2) + "\n")
    }

    private fun elapsedMillis(startNanos: Long): Double =
        (SystemClock.elapsedRealtimeNanos() - startNanos) / 1e6

    private fun delta(before: JSONObject, after: JSONObject, key: String): Long =
        after.getLong(key) - before.getLong(key)

    private data class Fixture(val label: String, val text: String)
    private data class Observation(val report: JSONObject, val samples: FloatArray)

    private companion object {
        const val VOICE_ID = "qwen3-lami-cute-realtime"
        const val SAMPLE_RATE = 24_000
        const val SAMPLES_PER_FRAME = 1_920
        const val SHORT_TEXT = "こんにちは。"
        const val CANCELLATION_TEXT =
            "散歩に備えて、動きやすい服装と靴を選びましょう。水筒やタオルも忘れずに持参してください。" +
                "公園では自然を楽しみながらゆっくり歩きましょう。帰り道も周りをよく見て安全に気をつけましょう。"
    }
}
