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

/** Fixed recorded codes only: no Talker, Code Predictor, audio playback, or preference changes. */
class LamiQwenStatefulGpuInstrumentedTest {
    @Test
    fun comparesFixedCodesOnFp32CpuAndStatefulGpu(): Unit = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e qwenStatefulGpuComparison true",
            args.getString("qwenStatefulGpuComparison") == "true")
        assumeTrue("Requires arm64 Android", "arm64-v8a" in Build.SUPPORTED_ABIS)
        val context = instrumentation.targetContext
        val files = context.filesDir.canonicalFile
        val fixturesDirectory = contained(files, "diagnostics/qwen-waveform-stateful-gpu/fixtures")
        val manifestFile = contained(fixturesDirectory, "manifest.json")
        val manifest = JSONObject(manifestFile.readText())
        require(manifest.getInt("schema") == 1 && manifest.getInt("sample_rate") == SAMPLE_RATE)
        require(manifest.getInt("codebooks") == CODEBOOKS && manifest.getInt("samples_per_frame") == SAMPLES_PER_FRAME)
        require(manifest.getString("codes_layout") == "codebook-major")
        require(manifest.getInt("cpu_gpu_pcm16_max_allowed") == 1 && manifest.getInt("warmup_repeats") == 1)
        val repeats = args.getString("qwenStatefulGpuRepeats")?.toInt()
            ?: manifest.optInt("measured_repeats", 2)
        val threads = args.getString("qwenStatefulGpuThreads")?.toInt() ?: 2
        require(repeats in 1..6 && threads in 1..8)
        val cases = readFixtures(fixturesDirectory, manifest.getJSONArray("cases"))
        require(cases.size == 5 && cases.map { it.frames }.sorted() == listOf(35, 39, 61, 83, 128))
        val models = manifest.getJSONObject("models")
        val cpuModel = contained(files, models.getString("cpu_waveform"))
        val gpuStateful = contained(files, models.getString("gpu_stateful"))
        val ropeCos = contained(files, models.getString("rope_cos"))
        val ropeSin = contained(files, models.getString("rope_sin"))
        val runtime = contained(files, models.getString("gpu_runtime"))
        require(runtime.isDirectory)
        require(cpuModel.name == LamiQwenStatefulWaveform.FILE_NAME)
        val expected = mapOf(
            "cpu_waveform" to Identity(cpuModel, 491_275_908L, CPU_SHA),
            "gpu_stateful" to Identity(gpuStateful, 456295128L, GPU_STATEFUL_SHA),
            "rope_cos" to Identity(ropeCos, 32768L, ROPE_COS_SHA),
            "rope_sin" to Identity(ropeSin, 32768L, ROPE_SIN_SHA),
            "libLiteRt.so" to Identity(contained(runtime, "libLiteRt.so"), 5_629_696L, RUNTIME_SHA),
            "libLiteRtClGlAccelerator.so" to Identity(contained(runtime, "libLiteRtClGlAccelerator.so"),
                3_253_032L, ACCELERATOR_SHA),
        )
        val directory = contained(files,
            "diagnostics/qwen-waveform-stateful-gpu/run-${System.currentTimeMillis()}-${SystemClock.elapsedRealtimeNanos()}")
        check(directory.mkdirs())
        val routeRows = JSONArray()
        val report = JSONObject().put("schema", 1)
            .put("scope", "Fixed-code waveform-only comparison; no generation, AudioTrack, or ordinary preference changes")
            .put("device", Build.MODEL).put("soc", Build.SOC_MODEL).put("sample_rate", SAMPLE_RATE)
            .put("manifest_path", manifestFile.path).put("manifest_sha256", sha256(manifestFile))
            .put("manifest", manifest).put("quality_scope", "3 actual phone CPU goldens; 83/128 host-derived history checks are not additional voice-quality samples").put("warmups_per_case_route", 1).put("measured_repeats", repeats)
            .put("cpu_threads", threads).put("gpu_threads", JSONObject.NULL).put("pcm16_max_allowed", 1).put("routes", routeRows)
            .put("model_order", JSONArray(listOf("cpu_stream8", "gpu_stateful8")))
            .put("model_residency", "Sequential open/close; only one decoder model is open at a time")
            .put("foreground_scope", QwenBenchmarkForeground.SCOPE)
            .put("timing_scope", "Synchronous waveform decode, state reset, output validation/copy; excludes warmup, file I/O and numerical comparisons")
            .put("pcm16_conversion", "roundToInt(clamp(sample,-1,1)*32767f), matching saved voice-quality goldens")
            .put("padding", "Final stateful8 call alone right-padded and cropped; all real frames retained; utterance resets between replays")
            .put("os_page_cache_flushed", false).put("passed", false)
        val cpuReferences = mutableMapOf<String, FloatArray>()
        val wake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LAMI:QwenStatefulGpu")
        var foreground: QwenBenchmarkForeground? = null
        var primaryFailure: Throwable? = null
        wake.acquire(20 * 60_000L)
        try {
            withTimeout(18 * 60_000L) {
                foreground = QwenBenchmarkForeground.launch(context)
                val visible = checkNotNull(foreground)
                report.put("foreground_start", visible.requireVisible())
                report.put("scheduler_before_verification", QwenBenchmarkForeground.schedulerSnapshot())
                val verificationStart = SystemClock.elapsedRealtimeNanos()
                verifyModels(files, manifest.getJSONArray("model_identities"), expected)
                report.put("model_verification_ms", elapsed(verificationStart))
                save(directory, report)

                val cpuRow = routeRow("cpu_stream8", cpuModel, CPU_SHA, null, routeRows)
                val cpuStart = SystemClock.elapsedRealtimeNanos()
                val cpu = LamiQwenStatefulWaveform.open(cpuModel,
                    { currentCoroutineContext().ensureActive() }, threads)
                try {
                    require(cpu.precision == "fp32")
                    cpuRow.put("load_ms", elapsed(cpuStart))
                        .put("load_scope", "Open includes pinned CPU artifact verification")
                        .put("hardware", "ExecuTorch CPU FP32 stateful decoder; native chunk widths up to8")
                    runCases("cpu_stream8", cases, repeats, directory, report, cpuRow, cpuReferences, visible) {
                        decodeCpu(cpu, it)
                    }
                } finally {
                    cpu.close()
                    cpuRow.put("closed", true)
                    save(directory, report)
                }
                currentCoroutineContext().ensureActive()
                val gpuRow = routeRow("gpu_stateful8", gpuStateful, GPU_STATEFUL_SHA, 8, routeRows)
                val started = SystemClock.elapsedRealtimeNanos()
                val constructionCallerTid = android.os.Process.myTid()
                val gpu = LamiQwenLiteRtStatefulDecoder(gpuStateful, runtime, ropeCos, ropeSin)
                try {
                    val evidence = gpu.hardwareEvidence
                    require(evidence.contains("GPU") && evidence.contains("full delegation") &&
                        evidence.contains("CPU excluded") && evidence.contains("FP32 requested") &&
                        evidence.contains("resident state")) { evidence }
                    gpuRow.put("load_ms", elapsed(started)).put("hardware", evidence)
                        .put("require_full_gpu_delegation", true).put("precision", "fp32")
                        .put("state_feedback", "Resident GPU ping-pong K/V, convolution histories and tails; no state readback")
                    gpu.reset()
                    val invalidCodes = cases.first().batches.first().copyOf().also { it[0] = 2048L }
                    val rejectedCode = runCatching { gpu.append(invalidCodes) }.exceptionOrNull()
                    val boundsResult = JSONObject().put("codebook", 0).put("invalid_code", 2048)
                        .put("scope", "Rejected before GPU dispatch; followed by reset and the real caller-hop replay")
                        .put("exception", rejectedCode?.toString() ?: JSONObject.NULL)
                        .put("passed", rejectedCode is IllegalStateException &&
                            rejectedCode.message?.contains("Invalid stateful waveform code") == true)
                        .put("excluded_from_measured_repeats", true)
                    gpuRow.put("invalid_code_rejection", boundsResult)
                    save(directory, report)
                    assertTrue("Code2048 must be rejected for the2048-entry firstcodebook", boundsResult.getBoolean("passed"))
                    val hopFixture = cases.first()
                    val callerHop = withContext(Dispatchers.Default) {
                        android.os.Process.myTid() to decodeGpu(gpu, hopFixture)
                    }
                    val hopResult = recordOutput(directory, "gpu_stateful8-${hopFixture.id}-caller-hop",
                        hopFixture, callerHop.second, cpuReferences[hopFixture.id])
                        .put("scope", "One real-fixture replay from a different coroutine caller; outside measured route repeats")
                        .put("constructor_caller_tid", constructionCallerTid)
                        .put("decode_caller_tid", callerHop.first)
                        .put("returned_caller_tid", android.os.Process.myTid())
                        .put("excluded_from_measured_repeats", true)
                    gpuRow.put("caller_thread_hop", hopResult)
                    save(directory, report)
                    assertTrue("Caller migration smoke failed PCM16 parity", hopResult.getBoolean("passed"))
                    check(callerHop.first != constructionCallerTid && android.os.Process.myTid() == constructionCallerTid) {
                        "Expected a different decode caller and return to the original caller"
                    }
                    runCases("gpu_stateful8", cases, repeats, directory, report,
                        gpuRow, cpuReferences, visible) { fixture -> decodeGpu(gpu, fixture) }
                } finally {
                    gpu.close()
                    gpuRow.put("closed", true)
                    save(directory, report)
                }
                report.put("foreground_end", visible.requireVisible())
                    .put("scheduler_after", QwenBenchmarkForeground.schedulerSnapshot()).put("passed", true)
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            report.put("passed", false).put("error", "${failure.javaClass.simpleName}: ${failure.message}")
            throw failure
        } finally {
            withContext(NonCancellable) {
                val cleanupFailure = runCatching { foreground?.close() }.exceptionOrNull()
                report.put("foreground_closed", cleanupFailure == null)
                if (cleanupFailure != null) {
                    report.put("passed", false).put("cleanup_error", cleanupFailure.toString())
                    primaryFailure?.addSuppressed(cleanupFailure)
                }
                if (wake.isHeld) wake.release()
                save(directory, report)
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("qwen_stateful_gpu_comparison", JSONObject().put("report", directory.resolve("report.json").path)
                        .put("passed", report.getBoolean("passed")).put("routes", routeRows.length()).toString())
                })
                if (primaryFailure == null && cleanupFailure != null) throw cleanupFailure
            }
        }
    }

    private suspend fun runCases(
        route: String, fixtures: List<Fixture>, repeats: Int, directory: File, report: JSONObject,
        routeRow: JSONObject, cpuReferences: MutableMap<String, FloatArray>, foreground: QwenBenchmarkForeground,
        decode: (Fixture) -> Decoded,
    ) {
        val cases = JSONArray()
        routeRow.put("cases", cases)
        for (fixture in fixtures) {
            currentCoroutineContext().ensureActive()
            foreground.requireVisible()
            val row = JSONObject().put("id", fixture.id).put("frames", fixture.frames)
                .put("samples", fixture.frames * SAMPLES_PER_FRAME).put("codes_sha256", fixture.codesSha)
                .put("golden_sha256", fixture.goldenSha).put("golden_scope", fixture.goldenScope)
                .put("measurements", JSONArray())
            cases.put(row)
            val warmup = decode(fixture)
            val warmupRow = recordOutput(directory, "$route-${fixture.id}-warmup", fixture, warmup,
                cpuReferences[fixture.id])
            row.put("warmup", warmupRow)
            save(directory, report)
            assertTrue("Warmup waveform failed the PCM16 gate: $route/${fixture.id}", warmupRow.getBoolean("passed"))
            val times = mutableListOf<Double>()
            repeat(repeats) { repeatIndex ->
                currentCoroutineContext().ensureActive()
                foreground.requireVisible()
                val actual = decode(fixture)
                val result = recordOutput(directory, "$route-${fixture.id}-round-${repeatIndex + 1}", fixture,
                    actual, cpuReferences[fixture.id]).put("round", repeatIndex + 1)
                row.getJSONArray("measurements").put(result)
                times += actual.ms
                if (route == "cpu_stream8" && repeatIndex == 0) cpuReferences[fixture.id] = actual.samples
                save(directory, report)
                assertTrue("Waveform failed the PCM16 gate: $route/${fixture.id}/$repeatIndex", result.getBoolean("passed"))
            }
            val sorted = times.sorted()
            val middle = sorted.size / 2
            row.put("median_decode_ms", if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2 else sorted[middle])
                .put("passed", true).put("foreground_after", foreground.requireVisible())
            save(directory, report)
        }
        routeRow.put("passed", true)
    }

    private fun decodeCpu(decoder: LamiQwenStatefulWaveform, fixture: Fixture): Decoded {
        val started = SystemClock.elapsedRealtimeNanos()
        decoder.reset()
        val output = FloatArray(fixture.frames * SAMPLES_PER_FRAME)
        var position = 0
        var firstMs = 0.0
        for ((index, batch) in fixture.batches.withIndex()) {
            val chunk = decoder.append(batch)
            require(chunk.size == batch.size / CODEBOOKS * SAMPLES_PER_FRAME)
            chunk.copyInto(output, position)
            position += chunk.size
            if (index == 0) firstMs = elapsed(started)
        }
        require(position == output.size && decoder.decodedFrames == fixture.frames)
        return Decoded(output, elapsed(started), firstMs, fixture.batches.size)
    }

    private fun decodeGpu(decoder: LamiQwenLiteRtStatefulDecoder, fixture: Fixture): Decoded {
        val started = SystemClock.elapsedRealtimeNanos()
        decoder.reset()
        val output = FloatArray(fixture.frames * SAMPLES_PER_FRAME)
        var position = 0
        var firstMs = 0.0
        for ((index, batch) in fixture.batches.withIndex()) {
            val chunk = decoder.append(batch, finalChunk = index == fixture.batches.lastIndex)
            require(chunk.size == batch.size / CODEBOOKS * SAMPLES_PER_FRAME)
            chunk.copyInto(output, position)
            position += chunk.size
            if (index == 0) firstMs = elapsed(started)
        }
        require(position == output.size)
        return Decoded(output, elapsed(started), firstMs, fixture.batches.size)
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
