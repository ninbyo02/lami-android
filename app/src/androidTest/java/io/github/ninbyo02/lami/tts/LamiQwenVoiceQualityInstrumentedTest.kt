package io.github.ninbyo02.lami.tts

import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Same-text audio references using the actual original CPU/GPU or realtime voice session. */
class LamiQwenVoiceQualityInstrumentedTest {
    @Test
    fun capturesOriginalAndRealtimeVoiceReferences(): Unit = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e voiceQuality true", args.getString("voiceQuality") == "true")
        assumeTrue("Requires arm64 Android", "arm64-v8a" in Build.SUPPORTED_ABIS)
        val selected = args.getString("voiceQualityVoice") ?: "legacy"
        val voiceId = when (selected) {
            "legacy" -> QWEN_LAMI_VOICE_MODEL_ID
            "realtime" -> QWEN_LAMI_REALTIME_VOICE_MODEL_ID
            "gpu" -> QWEN_LAMI_GPU_VOICE_MODEL_ID
            else -> error("voiceQualityVoice must be legacy, realtime or gpu")
        }
        val text = args.getString("voiceQualityText") ?: "こんにちは。ラミィがお手伝いします。"
        require(text.isNotBlank() && text.length <= 600)
        val rounds = args.getString("voiceQualityRounds")?.toInt() ?: 1
        require(rounds in 1..2)
        val foregroundRequested = args.getString("voiceQualityForeground")?.let {
            require(it == "true" || it == "false")
            it == "true"
        } ?: true
        val talkerSelector = args.getString("voiceQualityTalker") ?:
            if (selected == "realtime") LamiQwenRealtimeAssets.DEFAULT_TALKER_VARIANT else "full"
        require(talkerSelector == "full" || talkerSelector == "delta")
        val predictorSelector = args.getString("voiceQualityPredictor") ?: "native"
        require(predictorSelector in setOf("native", "q6", "reference", "exact"))
        val segmentation = args.getString("voiceQualitySegmentation") ?:
            if (selected == "realtime") "reference" else "low_latency"
        require(segmentation == "low_latency" || segmentation == "reference")
        val schedule = args.getString("voiceQualitySchedule") ?: "overlap"
        require(schedule == "overlap" || schedule == "codes_first")
        val waveformSelector = args.getString("voiceQualityWaveform") ?:
            if (selected == "realtime") LamiQwenRealtimeAssets.DEFAULT_WAVEFORM_SELECTOR else "fp32"
        require(waveformSelector in setOf("fp32", "fp16", "gpu_fp32"))
        val waveformThreads = args.getString("voiceQualityWaveformThreads")?.let { value ->
            requireNotNull(value.toIntOrNull()).also { require(it in 1..8) }
        }
        require(selected == "realtime" || (predictorSelector == "native" && segmentation == "low_latency" &&
            schedule == "overlap" && waveformThreads == null && waveformSelector == "fp32" && talkerSelector == "full")) {
            "Candidate selectors only apply to realtime voice"
        }
        val candidateProperties = buildMap {
            put(LamiQwenRealtimeAssets.TALKER_PROPERTY, talkerSelector)
            put(LamiQwenRealtimeAssets.WAVEFORM_PROPERTY, waveformSelector)
            put(LamiQwenAuditionRuntime.REALTIME_PREDICTOR_PROPERTY, predictorSelector)
            put(LamiQwenAuditionRuntime.REALTIME_SEGMENTATION_PROPERTY, segmentation)
            put(LamiQwenAuditionRuntime.REALTIME_SCHEDULE_PROPERTY, schedule)
            waveformThreads?.let { put("lami.qwen.realtime.waveformThreads", it.toString()) }
        }
        val previousCandidateProperties = candidateProperties.keys.associateWith(System::getProperty)
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve(
            "diagnostics/qwen-quality/run-${System.currentTimeMillis()}-${SystemClock.elapsedRealtimeNanos()}")
        check(directory.mkdirs())
        val rows = JSONArray()
        val report = JSONObject()
            .put("scope", "Direct production voice session with unthrottled PCM capture; no LLM or AudioTrack")
            .put("voice_kind", selected).put("voice_id", voiceId).put("text", text).put("rounds", rounds)
            .put("device", Build.MODEL).put("soc", Build.SOC_MODEL)
            .put("sample_rate", SAMPLE_RATE).put("foreground_requested", foregroundRequested)
            .put("predictor_requested_selector", predictorSelector)
            .put("talker_requested_selector", talkerSelector)
            .put("segmentation_requested", segmentation)
            .put("schedule_requested", schedule)
            .put("waveform_threads_requested", waveformThreads ?: JSONObject.NULL)
            .put("waveform_requested_selector", waveformSelector)
            .put("foreground_scope", if (foregroundRequested) QwenBenchmarkForeground.SCOPE else "No Activity launched")
            .put("android_tts_fallback_available", false).put("ordinary_preferences_modified", false)
            .put("os_page_cache_flushed", false).put("results", rows)
        val overrides = JSONObject()
        for (key in listOf("lami.qwen.realtime.topK", "lami.qwen.realtime.waveform",
                "lami.qwen.realtime.waveformThreads", "lami.qwen.realtime.predictorThreads")) {
            overrides.put(key, System.getProperty(key) ?: JSONObject.NULL)
        }
        report.put("process_local_runtime_overrides", overrides)
        val wake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LAMI:QwenVoiceQuality")
        wake.acquire(25 * 60_000L)
        var session: LamiResidentPcmSession? = null
        var foreground: QwenBenchmarkForeground? = null
        try {
            if (selected == "realtime") candidateProperties.forEach { (key, value) ->
                System.setProperty(key, value)
            }
            withTimeout(23 * 60_000L) {
                if (foregroundRequested) {
                    foreground = QwenBenchmarkForeground.launch(context)
                    report.put("foreground_activity_start", foreground?.requireVisible())
                }
                report.put("scheduler_before_prewarm", QwenBenchmarkForeground.schedulerSnapshot())
                val model = qwenAuditionModels(context).single { it.id == voiceId }
                report.put("voice_label", model.label)
                assertNull(model.unavailableReason, model.unavailableReason)
                val active = model.open()
                session = active
                (active as? LamiQwenRealtimeDiagnostics)?.setAttemptDiagnosticsEnabled(true)
                val preparation = SystemClock.elapsedRealtimeNanos()
                withTimeout(180_000L) { active.prewarm() }
                report.put("prewarm_ms", elapsed(preparation))
                    .put("prepared_backend", diagnostics(active))
                save(directory, report)
                repeat(rounds) { round ->
                    val row = JSONObject().put("round", round + 1)
                        .put("session_phase", if (round == 0) "first_stream_after_prewarm" else "resident")
                        .put("backend_before", diagnostics(active))
                    rows.put(row)
                    val pieces = mutableListOf<FloatArray>()
                    val arrivals = mutableListOf<Double>()
                    var totalSamples = 0
                    val started = SystemClock.elapsedRealtimeNanos()
                    var generationEnd = 0L
                    var failure: Throwable? = null
                    try {
                        withTimeout(600_000L) {
                            active.stream(text) { samples ->
                                check(samples.isNotEmpty()) { "Empty PCM callback" }
                                check(totalSamples.toLong() + samples.size <= MAX_CAPTURE_SAMPLES) {
                                    "Diagnostic audio exceeded 120 seconds"
                                }
                                arrivals += elapsed(started)
                                pieces += samples.copyOf()
                                totalSamples += samples.size
                            }
                        }
                        generationEnd = SystemClock.elapsedRealtimeNanos()
                    } catch (error: Throwable) {
                        failure = error
                        row.put("passed", false).put("error", "${error.javaClass.simpleName}: ${error.message}")
                        throw error
                    } finally {
                        val completedMs = if (generationEnd > 0) (generationEnd - started) / 1e6 else elapsed(started)
                        row.put("generation_ms", completedMs).put("stream_completed", failure == null)
                            .put("first_pcm_ms", arrivals.firstOrNull() ?: JSONObject.NULL)
                            .put("samples", totalSamples).put("audio_seconds", totalSamples.toDouble() / SAMPLE_RATE)
                            .put("generation_rtf", if (totalSamples > 0) completedMs * SAMPLE_RATE / (totalSamples * 1000.0) else JSONObject.NULL)
                            .put("timing_scope", "Unthrottled PCM sink including callback copies; analysis and WAV writing excluded")
                            .put("chunk_arrival_ms", JSONArray(arrivals))
                            .put("backend_after", diagnostics(active))
                            .put("scheduler_after", QwenBenchmarkForeground.schedulerSnapshot())
                        runCatching {
                            val samples = FloatArray(totalSamples)
                            var offset = 0
                            for (part in pieces) {
                                part.copyInto(samples, offset)
                                offset += part.size
                            }
                            describePcm(row, samples, pieces)
                            if (samples.isNotEmpty()) {
                                val wav = directory.resolve("round-${round + 1}-$selected.wav")
                                writeWave(wav, samples)
                                row.put("wav", wav.absolutePath)
                            }
                            foreground?.let { row.put("foreground_activity_after", it.requireVisible()) }
                            if (failure == null) {
                                assertTrue("No audio emitted", samples.isNotEmpty())
                                assertTrue("Non-finite PCM", samples.all(Float::isFinite))
                                assertTrue("PCM outside normalized range", samples.all { it in -1f..1f })
                                assertTrue("Audio is entirely silent", row.getDouble("peak") > 0.00001)
                                row.put("passed", true)
                            }
                        }.onFailure { analysisFailure ->
                            row.put("passed", false).put("capture_error", analysisFailure.toString())
                            val primaryFailure = failure
                            if (primaryFailure != null) primaryFailure.addSuppressed(analysisFailure) else throw analysisFailure
                        }
                        save(directory, report)
                        instrumentation.sendStatus(0, Bundle().apply {
                            putString("qwen_voice_quality", row.toString())
                            putString("qwen_voice_quality_report", directory.resolve("report.json").absolutePath)
                        })
                    }
                }
                report.put("passed", true)
            }
        } catch (error: Throwable) {
            report.put("passed", false).put("failure", "${error.javaClass.simpleName}: ${error.message}")
            throw error
        } finally {
            withContext(NonCancellable) {
                val wasSuccessful = report.optBoolean("passed")
                var cleanupFailure: Throwable? = null
                runCatching { withTimeout(60_000L) { session?.close() } }
                    .onFailure { report.put("session_cleanup_error", it.toString()); cleanupFailure = it }
                runCatching { foreground?.close() }
                    .onSuccess { report.put("foreground_activity_closed", foreground != null) }
                    .onFailure { report.put("foreground_cleanup_error", it.toString()); cleanupFailure = cleanupFailure ?: it }
                runCatching {
                    if (selected == "realtime") previousCandidateProperties.forEach { (key, value) ->
                        if (value == null) System.clearProperty(key) else System.setProperty(key, value)
                    }
                }.onFailure { report.put("property_cleanup_error", it.toString()); cleanupFailure = cleanupFailure ?: it }
                if (cleanupFailure != null) report.put("passed", false)
                try {
                    save(directory, report)
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("qwen_voice_quality_report", directory.resolve("report.json").absolutePath)
                    })
                } finally {
                    if (wake.isHeld) wake.release()
                }
                if (wasSuccessful && cleanupFailure != null) {
                    throw IllegalStateException("Voice quality test cleanup failed", cleanupFailure)
                }
            }
        }
    }

    private fun diagnostics(session: LamiResidentPcmSession): Any =
        runCatching { (session as? LamiQwenRealtimeDiagnostics)?.realtimeDiagnostics(includeAttempt = true) }
            .getOrElse { JSONObject().put("diagnostic_error", it.toString()) } ?: JSONObject.NULL

    private fun describePcm(row: JSONObject, samples: FloatArray, pieces: List<FloatArray>) {
        var finiteCount = 0
        var peak = 0f
        var energy = 0.0
        var clipped = 0
        var nearClipped = 0
        for (sample in samples) if (sample.isFinite()) {
            finiteCount++
            val magnitude = abs(sample)
            if (magnitude > peak) peak = magnitude
            energy += sample.toDouble() * sample
            if (magnitude >= 1f) clipped++
            if (magnitude >= 0.999f) nearClipped++
        }
        row.put("peak", peak)
            .put("rms", if (finiteCount == 0) 0.0 else sqrt(energy / finiteCount))
            .put("nonfinite_samples", samples.size - finiteCount)
            .put("clip_samples", clipped)
            .put("near_clip_samples", nearClipped)
            .put("pcm_chunks", pieces.size).put("chunk_samples", JSONArray(pieces.map { it.size }))
        val boundaries = JSONArray()
        var offset = 0
        for (index in pieces.indices) {
            val part = pieces[index]
            if (index > 0) {
                val previous = pieces[index - 1].last()
                val next = part.first()
                boundaries.put(JSONObject().put("sample_index", offset)
                    .put("time_ms", offset * 1000.0 / SAMPLE_RATE)
                    .put("previous_last", if (previous.isFinite()) previous else JSONObject.NULL)
                    .put("next_first", if (next.isFinite()) next else JSONObject.NULL)
                    .put("absolute_jump", if (previous.isFinite() && next.isFinite()) abs(next - previous) else JSONObject.NULL))
            }
            offset += part.size
        }
        row.put("chunk_boundaries", boundaries)
    }

    private fun writeWave(file: File, samples: FloatArray) {
        val byteCount = samples.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + byteCount)
            .put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
            .putShort(1).putShort(1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2)
            .putShort(2).putShort(16).put("data".toByteArray(Charsets.US_ASCII)).putInt(byteCount)
        file.outputStream().buffered().use { stream ->
            stream.write(header.array())
            val block = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in samples) {
                block.putShort((if (sample.isFinite()) sample.coerceIn(-1f, 1f) * 32767f else 0f).roundToInt().toShort())
                if (!block.hasRemaining()) {
                    stream.write(block.array())
                    block.clear()
                }
            }
            if (block.position() > 0) stream.write(block.array(), 0, block.position())
        }
    }

    private fun save(directory: File, report: JSONObject) {
        directory.resolve("report.json").writeText(report.toString(2) + "\n")
    }

    private fun elapsed(startNanos: Long): Double = (SystemClock.elapsedRealtimeNanos() - startNanos) / 1e6

    private companion object {
        const val SAMPLE_RATE = 24_000
        const val MAX_CAPTURE_SAMPLES = SAMPLE_RATE * 120
    }
}
