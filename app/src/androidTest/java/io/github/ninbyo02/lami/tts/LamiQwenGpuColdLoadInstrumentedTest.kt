package io.github.ninbyo02.lami.tts

import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** One GPU load per process; the external driver owns process restarts. */
class LamiQwenGpuColdLoadInstrumentedTest {
    @Test
    fun measuresPinnedGpuWaveformColdLoad(): Unit = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass qwenGpuColdLoad=true", args.getString("qwenGpuColdLoad") == "true")
        assumeTrue("Requires arm64", "arm64-v8a" in Build.SUPPORTED_ABIS)
        val enabled = when (args.getString("qwenGpuProgramCache") ?: "false") {
            "true" -> true
            "false" -> false
            else -> error("qwenGpuProgramCache must be true or false")
        }
        val blockedRoot = when (args.getString("qwenGpuCacheBlockedRoot") ?: "false") {
            "true" -> true
            "false" -> false
            else -> error("qwenGpuCacheBlockedRoot must be true or false")
        }
        require(!blockedRoot || enabled) { "Blocked-root check requires cache enabled" }
        val trial = args.getString("qwenGpuCacheTrialKey") ?: "stateful-program-cache-v1"
        require(trial.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")))
        val context = instrumentation.targetContext
        val fixtureRoot = contained(context.filesDir, "diagnostics/qwen-waveform-stateful-gpu/fixtures")
        val manifestFile = fixtureRoot.resolve("manifest.json")
        require(sha256(manifestFile) == "98a558c7814f3570812805eb5c60e0026ba55ba7231f39e172365a8f4b248cf6")
        val manifest = JSONObject(manifestFile.readText())
        val fixture = readFixtures(fixtureRoot, manifest.getJSONArray("cases")).single { it.id == "preview" }
        require(fixture.frames == 35 && fixture.golden.size == 67_200)
        val models = manifest.getJSONObject("models")
        val model = contained(context.filesDir, models.getString("gpu_stateful"))
        val runtime = contained(context.filesDir, models.getString("gpu_runtime"))
        val cosine = contained(context.filesDir, models.getString("rope_cos"))
        val sine = contained(context.filesDir, models.getString("rope_sin"))
        val cache = contained(context.cacheDir, "diagnostics/qwen-waveform-gpu-cache/" + trial)
        if (blockedRoot) {
            require(!cache.exists()) { "Blocked-root check requires a fresh owned trial key" }
            check(checkNotNull(cache.parentFile).mkdirs() || checkNotNull(cache.parentFile).isDirectory)
            cache.writeText("Diagnostic cache-directory blocker; no model or real cache data")
        }
        val directory = contained(context.filesDir, "diagnostics/qwen-waveform-gpu-cold/run-" +
            System.currentTimeMillis() + "-" + SystemClock.elapsedRealtimeNanos())
        check(directory.mkdirs())
        val report = JSONObject().put("schema", 1).put("passed", false)
            .put("process_id", android.os.Process.myPid()).put("device", Build.MODEL).put("soc", Build.SOC_MODEL)
            .put("build_fingerprint", Build.FINGERPRINT).put("sdk", Build.VERSION.SDK_INT)
            .put("cache_requested", enabled).put("trial_key", trial).put("cache_directory", cache.path)
            .put("cache_root_blocked_as_file", blockedRoot)
            .put("diagnostic_litert_verbose_logging", true)
            .put("manifest_sha256", sha256(manifestFile)).put("fixture_id", fixture.id)
            .put("scope", "One GPU constructor and real35frame replay per process; no generation or playback")
            .put("timing_scope", "GPU runtime/artifact verification, model open and decode; Activity/fixture setup excluded")
            .put("os_page_cache_flushed", false).put("driver_cache_cleared", false)
            .put("cache_hit_scope", "File presence is not a confirmed hit; retain LiteRT delegate load/flush logs")
            .put("foreground_scope", QwenBenchmarkForeground.SCOPE)
        var decoder: LamiQwenLiteRtStatefulDecoder? = null
        var foreground: QwenBenchmarkForeground? = null
        var primaryFailure: Throwable? = null
        val wake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LAMI:QwenGpuColdLoad")
        try {
            wake.acquire(10 * 60_000L)
            withTimeout(8 * 60_000L) {
                foreground = QwenBenchmarkForeground.launch(context)
                report.put("foreground_before", checkNotNull(foreground).requireVisible())
                    .put("scheduler_before", QwenBenchmarkForeground.schedulerSnapshot())
                    .put("cache_before", cacheInventory(cache))
                save(directory, report)
                val start = SystemClock.elapsedRealtimeNanos()
                require(runtime.resolve("libLiteRt.so").length() == 5_629_696L &&
                    sha256(runtime.resolve("libLiteRt.so")) == RUNTIME_SHA)
                require(runtime.resolve("libLiteRtClGlAccelerator.so").length() == 3_253_032L &&
                    sha256(runtime.resolve("libLiteRtClGlAccelerator.so")) == ACCELERATOR_SHA)
                report.put("runtime_verification_ms", elapsed(start))
                val openStart = SystemClock.elapsedRealtimeNanos()
                val gpu = LamiQwenLiteRtStatefulDecoder(model, runtime, cosine, sine,
                    cacheDirectory = if (enabled) cache else null, diagnosticCacheLogging = true)
                decoder = gpu
                val openEnd = SystemClock.elapsedRealtimeNanos()
                report.put("cache_fallback_reason", gpu.cacheFallbackReason ?: JSONObject.NULL)
                if (blockedRoot) {
                    check(gpu.cacheFallbackReason != null && gpu.programCacheEvidence.startsWith("program_cache=disabled")) {
                        "Unavailable cache must retain FP32 GPU execution with cache disabled"
                    }
                }
                val evidence = gpu.hardwareEvidence
                require(evidence.contains("GPU") && evidence.contains("full delegation") &&
                    evidence.contains("CPU excluded") && evidence.contains("FP32 requested") &&
                    evidence.contains("resident state"))
                report.put("gpu_constructor_ms", (openEnd - openStart) / 1e6)
                    .put("verification_and_open_ms", (openEnd - start) / 1e6)
                    .put("hardware", evidence).put("program_cache_evidence", gpu.programCacheEvidence)
                val pcm = FloatArray(fixture.frames * SAMPLES_PER_FRAME)
                val decodeStart = SystemClock.elapsedRealtimeNanos()
                gpu.reset()
                var position = 0
                var firstMs = 0.0
                val steps = JSONArray()
                for ((index, batch) in fixture.batches.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val stepStart = SystemClock.elapsedRealtimeNanos()
                    val chunk = gpu.append(batch, finalChunk = index == fixture.batches.lastIndex)
                    val stepEnd = SystemClock.elapsedRealtimeNanos()
                    require(chunk.size == batch.size / CODEBOOKS * SAMPLES_PER_FRAME)
                    chunk.copyInto(pcm, position)
                    position += chunk.size
                    steps.put(JSONObject().put("real_frames", batch.size / CODEBOOKS)
                        .put("decode_ms", (stepEnd - stepStart) / 1e6))
                    if (index == 0) {
                        firstMs = (stepEnd - decodeStart) / 1e6
                        report.put("cold_start_to_first_pcm_ms", (stepEnd - start) / 1e6)
                    }
                }
                require(position == pcm.size)
                val decodeMs = elapsed(decodeStart)
                report.put("cold_start_to_wave_complete_ms", elapsed(start)).put("steps", steps)
                val result = recordOutput(directory, "gpu-preview", fixture,
                    Decoded(pcm, decodeMs, firstMs, fixture.batches.size), null)
                report.put("waveform", result).put("cache_after_decode", cacheInventory(cache))
                    .put("foreground_after", checkNotNull(foreground).requireVisible())
                    .put("scheduler_after", QwenBenchmarkForeground.schedulerSnapshot())
                save(directory, report)
                assertTrue("Cold-load waveform differs from original CPU golden", result.getBoolean("passed"))
                report.put("passed", true)
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            runCatching { report.put("passed", false).put("error", failure.toString()) }
                .exceptionOrNull()?.let { if (it !== failure) failure.addSuppressed(it) }
            throw failure
        } finally {
            withContext(NonCancellable) {
                val cleanupFailures = mutableListOf<Pair<String, Throwable>>()
                fun cleanup(stage: String, action: () -> Unit): Boolean = try {
                    action()
                    true
                } catch (failure: Throwable) {
                    cleanupFailures.add(stage to failure)
                    false
                }
                fun updateCleanupReport() {
                    if (cleanupFailures.isNotEmpty()) {
                        report.put("passed", false).put("cleanup_errors", JSONArray().apply {
                            cleanupFailures.forEach { (stage, failure) ->
                                put(JSONObject().put("stage", stage).put("error", failure.toString()))
                            }
                        })
                    }
                }
                val closeStart = SystemClock.elapsedRealtimeNanos()
                val closed = cleanup("decoder_close") { decoder?.close() }
                cleanup("close_metadata") { report.put("close_ms", elapsed(closeStart)).put("closed", closed) }
                cleanup("cache_inventory") { report.put("cache_after_close", cacheInventory(cache)) }
                cleanup("cache_snapshot") {
                    report.put("program_cache_after_close", decoder?.cacheSnapshot()?.toString() ?: JSONObject.NULL)
                }
                cleanup("foreground_close") { foreground?.close() }
                cleanup("wake_release") { if (wake.isHeld) wake.release() }
                cleanup("report_save") {
                    updateCleanupReport()
                    save(directory, report)
                }
                cleanup("instrumentation_status") {
                    updateCleanupReport()
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("qwen_gpu_cold_load", JSONObject().put("report", directory.resolve("report.json").path)
                            .put("passed", report.getBoolean("passed")).put("cache_requested", enabled).toString())
                    })
                }
                if (cleanupFailures.isNotEmpty()) {
                    // Retain late save/status failures in the report when storage permits.
                    cleanup("failure_report_save") {
                        updateCleanupReport()
                        save(directory, report)
                    }
                }
                val primary = primaryFailure
                val terminal = primary ?: cleanupFailures.firstOrNull()?.second
                if (terminal != null) {
                    cleanupFailures.forEach { (_, failure) ->
                        if (failure !== terminal) terminal.addSuppressed(failure)
                    }
                    if (primary == null) throw terminal
                }
            }
        }
    }

    private fun cacheInventory(root: File): JSONObject {
        val files = if (root.isDirectory) root.walkTopDown().filter { it.isFile }.take(4096).toList() else emptyList()
        return JSONObject().put("exists", root.exists()).put("file_count", files.size)
            .put("bytes", files.sumOf { it.length() }).put("files", JSONArray().apply {
                files.forEach { file -> put(JSONObject().put("relative_path", file.relativeTo(root).path).put("bytes", file.length())) }
            })
    }

    private fun recordOutput(directory: File, stem: String, fixture: Fixture, actual: Decoded, cpu: FloatArray?): JSONObject {
        val raw = directory.resolve("$stem.f32le")
        writeRaw(raw, actual.samples)
        require(actual.samples.size == fixture.frames * SAMPLES_PER_FRAME)
        require(actual.samples.all { it.isFinite() && it in -1f..1f }) { "Nonfinite or out-of-range PCM: $stem" }
        val pcm16 = quantize(actual.samples)
        val wav = directory.resolve("$stem.wav")
        writeWave(wav, pcm16)
        val golden = differences(fixture.goldenFloat, fixture.golden, actual.samples, pcm16)
        val comparedCpu = cpu?.let { differences(it, quantize(it), actual.samples, pcm16) }
        val passes = golden.getInt("max_abs_pcm16") <= 1 && (comparedCpu == null || comparedCpu.getInt("max_abs_pcm16") <= 1)
        return JSONObject().put("golden_scope", fixture.goldenScope)
            .put("decode_ms", actual.ms).put("first_chunk_ready_ms", actual.firstMs)
            .put("chunks", actual.chunks).put("samples", actual.samples.size)
            .put("audio_seconds", actual.samples.size.toDouble() / SAMPLE_RATE)
            .put("decode_rtf", actual.ms * SAMPLE_RATE / (actual.samples.size * 1000.0))
            .put("raw_f32le", raw.path).put("raw_sha256", sha256(raw))
            .put("wav", wav.path).put("wav_sha256", sha256(wav))
            .put("versus_fixture_golden", golden)
            .put("golden_float_scope", "Fixture golden PCM16/32767 compared with raw candidate float; includes reference quantization")
            .put("versus_cpu_stream8", comparedCpu ?: JSONObject.NULL)
            .put("nonfinite_samples", 0).put("peak", actual.samples.maxOf { abs(it) })
            .put("passed", passes)
    }

    private fun differences(reference: FloatArray, reference16: ShortArray, actual: FloatArray, actual16: ShortArray): JSONObject {
        require(reference.size == actual.size && reference16.size == actual16.size && reference.size == reference16.size)
        var maximum = 0
        var differing = 0
        var error16 = 0.0
        var signal16 = 0.0
        var maximumFloat = 0.0
        var errorFloat = 0.0
        var signalFloat = 0.0
        for (i in actual.indices) {
            val delta16 = actual16[i].toInt() - reference16[i].toInt()
            maximum = maxOf(maximum, abs(delta16))
            if (delta16 != 0) differing++
            error16 += delta16.toDouble() * delta16
            signal16 += reference16[i].toDouble() * reference16[i]
            val delta = actual[i].toDouble() - reference[i]
            maximumFloat = maxOf(maximumFloat, abs(delta))
            errorFloat += delta * delta
            signalFloat += reference[i].toDouble() * reference[i]
        }
        return JSONObject().put("samples", actual.size).put("max_abs_pcm16", maximum)
            .put("different_pcm16_samples", differing).put("rms_pcm16", sqrt(error16 / actual.size))
            .put("pcm16_snr_db", snr(signal16, error16)).put("pcm16_infinite_snr", signal16 > 0 && error16 == 0.0)
            .put("max_abs_float", maximumFloat).put("rms_float", sqrt(errorFloat / actual.size))
            .put("float_snr_db", snr(signalFloat, errorFloat)).put("float_infinite_snr", signalFloat > 0 && errorFloat == 0.0)
            .put("alignment", "Unchanged sample indices; no shifting, resampling, normalization or trimming")
    }

    private fun snr(signal: Double, error: Double): Any =
        if (signal > 0 && error > 0) 10.0 * log10(signal / error) else JSONObject.NULL

    private fun readFixtures(directory: File, array: JSONArray): List<Fixture> {
        val ids = mutableSetOf<String>()
        return List(array.length()) { index ->
            val item = array.getJSONObject(index)
            val id = item.getString("id")
            require(id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,48}")) && ids.add(id))
            val frames = item.getInt("frames")
            require(frames in 2..128 && item.getInt("samples") == frames * SAMPLES_PER_FRAME)
            val codesFile = contained(directory, item.getString("codes_file"))
            val goldenFile = contained(directory, item.getString("golden_wav"))
            require(codesFile.isFile && codesFile.length() == frames.toLong() * CODEBOOKS * Long.SIZE_BYTES)
            require(codesFile.length() == item.getLong("codes_bytes"))
            val codesSha = sha256(codesFile)
            val goldenSha = sha256(goldenFile)
            require(codesSha == item.getString("codes_sha256") && goldenSha == item.getString("golden_sha256"))
            val bytes = ByteBuffer.wrap(codesFile.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            val codes = LongArray(frames * CODEBOOKS) { bytes.long }
            require(codes.all { it in 0L..2047L })
            val batches = (0 until frames step 8).map { start ->
                val count = minOf(8, frames - start)
                LongArray(count * CODEBOOKS).also { batch ->
                    for (book in 0 until CODEBOOKS) {
                        codes.copyInto(batch, book * count, book * frames + start, book * frames + start + count)
                    }
                }
            }
            val golden = readGoldenWave(goldenFile)
            require(golden.size == frames * SAMPLES_PER_FRAME)
            Fixture(id, frames, codes, batches, codesSha, goldenSha, item.getString("golden_scope"), golden,
                FloatArray(golden.size) { golden[it].toFloat() / 32767f })
        }
    }

    private fun verifyModels(root: File, array: JSONArray, expected: Map<String, Identity>) {
        require(array.length() == expected.size)
        val seen = mutableSetOf<String>()
        for (index in 0 until array.length()) {
            val declared = array.getJSONObject(index)
            val id = declared.getString("id")
            require(seen.add(id))
            val identity = requireNotNull(expected[id]) { "Unexpected model identity: $id" }
            val file = contained(root, declared.getString("path"))
            require(file == identity.file && file.isFile && file.length() == identity.bytes)
            require(declared.getLong("bytes") == identity.bytes && declared.getString("sha256") == identity.sha)
            require(sha256(file) == identity.sha) { "Pinned model/runtime digest mismatch: $id" }
        }
        require(seen == expected.keys)
    }

    private fun readGoldenWave(file: File): ShortArray {
        val data = file.readBytes()
        require(data.size >= 44)
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        fun fourcc(offset: Int) = String(data, offset, 4, Charsets.US_ASCII)
        require(fourcc(0) == "RIFF" && fourcc(8) == "WAVE")
        val riffEnd = (buffer.getInt(4).toLong() and 0xffffffffL) + 8
        require(riffEnd == data.size.toLong())
        var cursor = 12
        var formatSeen = false
        var samples: ShortArray? = null
        while (cursor.toLong() + 8 <= riffEnd) {
            val name = fourcc(cursor)
            val length = buffer.getInt(cursor + 4).toLong() and 0xffffffffL
            val start = cursor + 8
            val end = start.toLong() + length
            require(end <= riffEnd && length <= Int.MAX_VALUE)
            if (name == "fmt ") {
                require(!formatSeen && length >= 16)
                require(buffer.getShort(start).toInt() == 1 && buffer.getShort(start + 2).toInt() == 1)
                require(buffer.getInt(start + 4) == SAMPLE_RATE && buffer.getInt(start + 8) == SAMPLE_RATE * 2)
                require(buffer.getShort(start + 12).toInt() == 2 && buffer.getShort(start + 14).toInt() == 16)
                formatSeen = true
            } else if (name == "data") {
                require(samples == null && length > 0 && length % 2 == 0L)
                val pcm = ByteBuffer.wrap(data, start, length.toInt()).order(ByteOrder.LITTLE_ENDIAN)
                samples = ShortArray(length.toInt() / 2) { pcm.short }
            }
            val next = end + (length and 1L)
            require(next <= riffEnd)
            cursor = next.toInt()
        }
        require(formatSeen && cursor.toLong() == riffEnd)
        return requireNotNull(samples)
    }

    private fun contained(root: File, relative: String): File {
        require(relative.isNotBlank() && !File(relative).isAbsolute)
        val base = root.canonicalFile
        val path = base.resolve(relative).canonicalFile
        require(path != base && path.toPath().startsWith(base.toPath())) { "Path escapes staged app files" }
        return path
    }

    private fun quantize(samples: FloatArray): ShortArray = ShortArray(samples.size) {
        (samples[it].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
    }

    private fun writeRaw(file: File, samples: FloatArray) {
        check(!file.exists())
        val bytes = ByteBuffer.allocate(samples.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asFloatBuffer().put(samples)
        file.writeBytes(bytes.array())
    }

    private fun writeWave(file: File, samples: ShortArray) {
        check(!file.exists())
        val bytes = ByteBuffer.allocate(44 + samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + samples.size * 2)
            .put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16).putShort(1).putShort(1)
            .putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16)
            .put("data".toByteArray(Charsets.US_ASCII)).putInt(samples.size * 2)
        for (sample in samples) bytes.putShort(sample)
        file.writeBytes(bytes.array())
    }

    private fun routeRow(id: String, file: File, sha: String, frames: Int?, output: JSONArray): JSONObject =
        JSONObject().put("id", id).put("model", file.path).put("model_sha256", sha)
            .put("static_frames", frames ?: JSONObject.NULL).also { output.put(it) }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val block = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(block)
                if (count < 0) break
                digest.update(block, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun save(directory: File, report: JSONObject) {
        directory.resolve("report.json").writeText(report.toString(2) + "\n")
    }

    private fun elapsed(start: Long): Double = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
    private data class Identity(val file: File, val bytes: Long, val sha: String)
    private data class Fixture(val id: String, val frames: Int, val codes: LongArray, val batches: List<LongArray>,
        val codesSha: String, val goldenSha: String, val goldenScope: String, val golden: ShortArray, val goldenFloat: FloatArray)
    private data class Decoded(val samples: FloatArray, val ms: Double, val firstMs: Double, val chunks: Int)

    private companion object {
        const val SAMPLE_RATE = 24_000
        const val CODEBOOKS = 16
        const val SAMPLES_PER_FRAME = 1920
        const val CPU_SHA = "996e570fda4f970c3e4d4fbd6ba093dd35c91f5b089b154ae2bbd445fa14d3d6"
        const val GPU_STATEFUL_SHA = "5c6c1c84805902b6c33f97259f9c8479fc3a79fb38117e1131223cf594d252dc"
        const val ROPE_COS_SHA = "00b9bab732d907ca6a87b99d2ed514ca29e60de748071f2950a175df8de456d8"
        const val ROPE_SIN_SHA = "a50ce779fe749ebb5e5f3972efdb1e4758cdb634ceaca229dc43fc4528a9ae13"
        const val RUNTIME_SHA = "e5b7e3413a8b428b1a1b669f368cf613058868bc7b63e10d0b9c2e6ba55c97d8"
        const val ACCELERATOR_SHA = "c200369269a3994b646a8d0ac56ff29127c6ce742abcfd345a7d478eab3b6c6d"
    }
}
