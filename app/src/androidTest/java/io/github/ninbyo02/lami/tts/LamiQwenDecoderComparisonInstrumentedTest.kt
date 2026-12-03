package io.github.ninbyo02.lami.tts

import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiQwenDecoderComparisonInstrumentedTest {
    private var screenWakeLock: PowerManager.WakeLock? = null

    @Before
    @Suppress("DEPRECATION")
    fun keepBenchmarkScreenAwake() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        if (!args.containsKey("qwenBackend") && !args.containsKey("qwenFixedCodesSha256") &&
            args.getString("qwenAndroidTts") != "true" && !args.containsKey("qwenOrtSha256")) return
        val power = instrumentation.targetContext.getSystemService(PowerManager::class.java)
        screenWakeLock = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:QwenBenchmark").also {
            it.acquire(5 * 60_000L)
        }
    }

    @After
    fun releaseBenchmarkScreen() {
        screenWakeLock?.let { if (it.isHeld) it.release() }
        screenWakeLock = null
    }

    @Test fun compareAcceleratedDecoder() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e qwenBackend to select the candidate", args.containsKey("qwenBackend"))
        val root = instrumentation.targetContext.filesDir
        val config = benchmarkBackend(root, args)
        val input = benchmarkCodes(root, args)
        val codes = input.second
        val bundle = root.resolve("local_models/tts_audition/qwen3/lami-cute").canonicalFile
        val warmups = args.getString("qwenWarmups")?.toInt() ?: 2
        val repeats = args.getString("qwenIterations")?.toInt() ?: 7
        require(warmups in 1..10 && repeats in 2..30)
        val verificationStart = SystemClock.elapsedRealtimeNanos()
        config.verify()
        val verificationMs = elapsed(verificationStart)
        val runtime = LamiQwenAuditionRuntime.open(bundle) { currentCoroutineContext().ensureActive() }
        try {
            val start = SystemClock.elapsedRealtimeNanos()
            config.open(runtime).use { candidate ->
                val loadMs = elapsed(start)
                val referencePcm = runtime.decodeAudioCodes(codes)
                val (firstMs, candidatePcm) = measure { candidate.decode(codes) }
                val peakAndRms = difference(referencePcm, candidatePcm)
                repeat(warmups - 1) {
                    runtime.decodeAudioCodes(codes)
                    candidate.decode(codes)
                }
                val cpuTimes = mutableListOf<Double>()
                val candidateTimes = mutableListOf<Double>()
                repeat(repeats) { iteration ->
                    if (iteration % 2 == 0) {
                        cpuTimes += measure { runtime.decodeAudioCodes(codes) }.first
                        candidateTimes += measure { candidate.decode(codes) }.first
                    } else {
                        candidateTimes += measure { candidate.decode(codes) }.first
                        cpuTimes += measure { runtime.decodeAudioCodes(codes) }.first
                    }
                }
                val report = qualityReport(referencePcm, candidatePcm).apply {
                    put("backend", config.id)
                    put("hardware", candidate.hardwareEvidence)
                    put("model_sha256", config.modelSha256)
                    put("codes_sha256", input.first)
                    put("frames", codes.size / 16)
                    put("model_verification_ms", verificationMs)
                    put("decoder_load_ms", loadMs)
                    put("first_decoder_ms", firstMs)
                    put("executorch_ms", JSONArray(cpuTimes))
                    put("candidate_ms", JSONArray(candidateTimes))
                    put("same_pcm", peakAndRms.first <= 1e-5 && peakAndRms.second <= 1e-6)
                    put("profile", candidate.finishProfile())
                }
                args.getString("qwenOutput")?.let { outputName ->
                    val output = benchmarkPath(root, outputName)
                    output.mkdirs()
                    writePcm(output.resolve("executorch.f32le"), referencePcm)
                    writePcm(output.resolve("${config.id}.f32le"), candidatePcm)
                }
                instrumentation.sendStatus(0, Bundle().apply { putString("qwen_hardware_decoder", report.toString()) })
            }
        } finally {
            runtime.close()
        }
    }

    @Test fun measureFixedCodesOnCpu() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e qwenFixedCodesSha256 with the staged codes digest", args.containsKey("qwenFixedCodesSha256"))
        val root = instrumentation.targetContext.filesDir
        val input = root.resolve("diagnostics/qwen-runtime/fixed16-codes.i64le")
        assertEquals(args.getString("qwenFixedCodesSha256"), sha256(input))
        val bytes = ByteBuffer.wrap(input.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16 * 16 * Long.SIZE_BYTES, bytes.remaining())
        val codes = LongArray(16 * 16) { bytes.long }
        assertTrue(codes.all { it in 0L..2047L })
        val bundle = root.resolve("local_models/tts_audition/qwen3/lami-cute").canonicalFile
        val runtime = LamiQwenAuditionRuntime.open(bundle) { currentCoroutineContext().ensureActive() }
        try {
            val warmups = args.getString("qwenWarmups")?.toInt() ?: 2
            val repeats = args.getString("qwenIterations")?.toInt() ?: 7
            require(warmups in 1..10 && repeats in 2..30)
            repeat(warmups) { runtime.decodeAudioCodes(codes) }
            val timings = List(repeats) { measure { runtime.decodeAudioCodes(codes) }.first }
            instrumentation.sendStatus(0, Bundle().apply {
                val result = JSONObject().put("codes_sha256", args.getString("qwenFixedCodesSha256"))
                    .put("frames", 16).put("executorch_decoder_ms", JSONArray(timings))
                putString("qwen_fixed_cpu", result.toString())
            })
        } finally {
            runtime.close()
        }
    }

    @Test fun synthesizeThroughAndroidTts() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue("Pass -e qwenAndroidTts true to enable the debug TTS engine for this test",
            InstrumentationRegistry.getArguments().getString("qwenAndroidTts") == "true")
        val component = ComponentName(context, LamiQwenBenchmarkTtsService::class.java)
        val packageManager = context.packageManager
        val previousState = packageManager.getComponentEnabledSetting(component)
        val args = InstrumentationRegistry.getArguments()
        val config = benchmarkBackend(context.filesDir, args)
        val text = args.getString("qwenText") ?: "こんにちは。ラミィがお手伝いします。"
        val rounds = args.getString("qwenAndroidTtsResidentRounds")?.toInt() ?: 1
        val predictor = args.getString("qwenPredictorModel")?.let { name ->
            LamiQwenBenchmarkPredictor(
                model = benchmarkPath(context.filesDir, name),
                sha256 = requireNotNull(args.getString("qwenPredictorSha256")),
                runtimeDirectory = benchmarkPath(context.filesDir,
                    requireNotNull(args.getString("qwenPredictorRuntimeDir"))),
            )
        }
        val talker = args.getString("qwenTalkerModel")?.let { name ->
            LamiQwenBenchmarkTalker(
                model = benchmarkPath(context.filesDir, name),
                sha256 = requireNotNull(args.getString("qwenTalkerSha256")),
                runtimeDirectory = benchmarkPath(context.filesDir,
                    requireNotNull(args.getString("qwenTalkerRuntimeDir"))),
            )
        }
        val benchmark = LamiQwenBenchmarkTtsService.Benchmark(config, rounds, predictor, talker)
        val previousBenchmark = LamiQwenBenchmarkTtsService.activeBenchmark.getAndSet(benchmark)
        var engine: TextToSpeech? = null
        try {
            packageManager.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP)
            val init = CountDownLatch(1)
            var initStatus = TextToSpeech.ERROR
            instrumentation.runOnMainSync {
                engine = TextToSpeech(context, { status ->
                    initStatus = status
                    init.countDown()
                }, context.packageName)
            }
            assertTrue("Android TTS did not initialize", init.await(15, TimeUnit.SECONDS))
            assertEquals(TextToSpeech.SUCCESS, initStatus)
            val tts = checkNotNull(engine)
            assertTrue(tts.setLanguage(Locale.JAPAN) >= TextToSpeech.LANG_AVAILABLE)
            var firstWavHash: String? = null
            for (round in 1..rounds) {
                val wav = File.createTempFile("qwen-android-tts-", ".wav", context.cacheDir)
                try {
                    val report = measureAndroidTts(tts, text, wav, config.id, round)
                    val wavHash = sha256(wav)
                    val referenceHash = firstWavHash ?: wavHash
                    firstWavHash = referenceHash
                    report.put("wav_sha256", wavHash).put("same_wav_as_first", wavHash == referenceHash)
                    args.getString("qwenOutput")?.let { outputName ->
                        val output = benchmarkPath(context.filesDir, outputName)
                        val destination = if (rounds == 1) output else output.resolve("round-$round")
                        destination.mkdirs()
                        wav.copyTo(destination.resolve("${config.id}.wav"), overwrite = true)
                    }
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("qwen_android_tts", report.toString())
                    })
                } finally {
                    wav.delete()
                }
            }
        } finally {
            engine?.shutdown()
            LamiQwenBenchmarkTtsService.activeBenchmark.set(previousBenchmark)
            packageManager.setComponentEnabledSetting(component, previousState, PackageManager.DONT_KILL_APP)
        }
    }

    private fun measureAndroidTts(tts: TextToSpeech, text: String, wav: File, backend: String, round: Int): JSONObject {
        val id = "qwen-$round"
        val done = CountDownLatch(1)
        val firstAudio = AtomicLong()
        var result = TextToSpeech.ERROR
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onAudioAvailable(utteranceId: String?, audio: ByteArray) {
                if (utteranceId == id && audio.isNotEmpty()) firstAudio.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId != id) return
                result = TextToSpeech.SUCCESS
                done.countDown()
            }

            @Deprecated("Legacy callback")
            override fun onError(utteranceId: String?) = onError(utteranceId, TextToSpeech.ERROR)

            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId != id) return
                result = errorCode
                done.countDown()
            }
        })
        val started = SystemClock.elapsedRealtimeNanos()
        LamiQwenBenchmarkTtsService.lastCompletion.set(null)
        assertEquals(TextToSpeech.SUCCESS, tts.synthesizeToFile(text, Bundle(), wav, id))
        assertTrue("Android TTS did not finish", done.await(180, TimeUnit.SECONDS))
        val ms = elapsed(started)
        assertEquals(TextToSpeech.SUCCESS, result)
        val completion = checkNotNull(LamiQwenBenchmarkTtsService.lastCompletion.get())
        assertTrue(completion.completedAtNanos >= started)
        assertEquals(backend, completion.backend)
        assertEquals(round, completion.round)
        assertEquals(round > 1, completion.reused)
        assertTrue(if (completion.reused) completion.loadNanos == 0L else completion.loadNanos > 0L)
        assertTrue(firstAudio.get() >= started)
        assertTrue(completion.prefillNanos in 1..completion.codeNanos)
        assertTrue(completion.talkerNanos > 0 && completion.predictorNanos > 0)
        assertTrue(completion.talkerNanos + completion.predictorNanos <= completion.codeNanos)
        val speechMs = completion.samples * 1e3 / LamiPcmContract.SAMPLE_RATE
        val bytes = wav.readBytes()
        assertEquals(44 + completion.samples * Short.SIZE_BYTES, bytes.size)
        assertTrue(bytes.copyOfRange(0, 4).decodeToString() == "RIFF")
        assertTrue(bytes.drop(44).any { it != 0.toByte() })
        return JSONObject().put("backend", backend).put("hardware", completion.hardware)
            .put("round", round).put("resident", completion.reused)
            .put("synthesis_ms", ms).put("first_audio_callback_ms", (firstAudio.get() - started) / 1e6)
            .put("engine_first_pcm_ms", completion.firstPcmNanos / 1e6)
            .put("model_load_ms", completion.loadNanos / 1e6).put("code_ms", completion.codeNanos / 1e6)
            .put("prefill_ms", completion.prefillNanos / 1e6)
            .put("talker_ms", completion.talkerNanos / 1e6)
            .put("talker_hardware", completion.talkerHardware)
            .put("code_predictor_hardware", completion.predictorHardware)
            .put("code_predictor_ms", completion.predictorNanos / 1e6)
            .put("code_after_prefill_ms", (completion.codeNanos - completion.prefillNanos) / 1e6)
            .put("decoder_ms", completion.decodeNanos / 1e6).put("samples", completion.samples)
            .put("audio_duration_ms", speechMs)
            .put("generation_rtf", (completion.codeNanos + completion.decodeNanos) / 1e6 / speechMs)
            .put("wav_bytes", bytes.size).put("profile", completion.profile)
    }

    @Test fun compareSameVoiceCodes() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e qwenOrtSha256 with the staged decoder digest", args.containsKey("qwenOrtSha256"))
        val root = instrumentation.targetContext.filesDir
        val bundle = root.resolve("local_models/tts_audition/qwen3/lami-cute").canonicalFile
        val onnx = root.resolve("diagnostics/qwen-runtime/decoder.onnx")
        assertEquals(args.getString("qwenOrtSha256"), sha256(onnx))
        val threads = args.getString("qwenOrtThreads")?.toInt() ?: 2
        val iterations = args.getString("qwenIterations")?.toInt() ?: 5
        require(threads in 1..8 && iterations in 2..12)
        val loadStarted = SystemClock.elapsedRealtimeNanos()
        val runtime = LamiQwenAuditionRuntime.open(bundle) { currentCoroutineContext().ensureActive() }
        val executorchLoad = elapsed(loadStarted)
        try {
            val ortLoadStarted = SystemClock.elapsedRealtimeNanos()
            LamiQwenOrtDecoder(onnx, threads).use { ort ->
                val ortLoad = elapsed(ortLoadStarted)
                for ((index, text) in listOf("はい。", "こんにちは。ラミィがお手伝いします。").withIndex()) {
                    val start = SystemClock.elapsedRealtimeNanos()
                    val codes = runtime.generateAudioCodes(text) { currentCoroutineContext().ensureActive() }
                    val codecMs = elapsed(start)
                    val baseline = measure { runtime.decodeAudioCodes(codes) }
                    val candidate = measure { ort.decode(codes) }
                    val baselineTimes = mutableListOf<Double>()
                    val candidateTimes = mutableListOf<Double>()
                    repeat(iterations) { iteration ->
                        if (iteration % 2 == 0) {
                            baselineTimes += measure { runtime.decodeAudioCodes(codes) }.first
                            candidateTimes += measure { ort.decode(codes) }.first
                        } else {
                            candidateTimes += measure { ort.decode(codes) }.first
                            baselineTimes += measure { runtime.decodeAudioCodes(codes) }.first
                        }
                    }
                    val (peak, rms) = difference(baseline.second, candidate.second)
                    val result = JSONObject()
                        .put("fixture", index + 1)
                        .put("frames", codes.size / 16)
                        .put("samples", baseline.second.size)
                        .put("codec_ms", codecMs)
                        .put("executorch_synthesis_ms", codecMs + baseline.first)
                        .put("ort_hybrid_synthesis_ms", codecMs + candidate.first)
                        .put("executorch_bundle_load_ms", executorchLoad)
                        .put("ort_decoder_load_ms", ortLoad)
                        .put("ort_threads", threads)
                        .put("executorch_first_for_shape_ms", baseline.first)
                        .put("ort_first_for_shape_ms", candidate.first)
                        .put("executorch_decoder_ms", JSONArray(baselineTimes))
                        .put("ort_decoder_ms", JSONArray(candidateTimes))
                        .put("peak_pcm_delta", peak)
                        .put("rms_pcm_delta", rms)
                    instrumentation.sendStatus(0, Bundle().apply { putString("qwen_decoder_comparison", result.toString()) })
                    assertTrue("PCM error is above the experimental tolerance: $result", peak <= 1e-5 && rms <= 1e-6)
                }
            }
        } finally {
            runtime.close()
        }
    }

    private fun measure(decode: () -> FloatArray): Pair<Double, FloatArray> {
        val start = SystemClock.elapsedRealtimeNanos()
        val pcm = decode()
        return elapsed(start) to pcm
    }

    private fun elapsed(start: Long): Double = (SystemClock.elapsedRealtimeNanos() - start) / 1e6

    private fun difference(reference: FloatArray, candidate: FloatArray): Pair<Double, Double> {
        assertEquals(reference.size, candidate.size)
        var peak = 0.0
        var sum = 0.0
        for (index in reference.indices) {
            val error = abs(reference[index].toDouble() - candidate[index])
            peak = maxOf(peak, error)
            sum += error * error
        }
        return peak to sqrt(sum / reference.size)
    }

    private fun qualityReport(reference: FloatArray, candidate: FloatArray): JSONObject {
        val (peak, rms) = difference(reference, candidate)
        var dot = 0.0
        var referencePower = 0.0
        var candidatePower = 0.0
        for (index in reference.indices) {
            val expected = reference[index].toDouble()
            val actual = candidate[index].toDouble()
            dot += expected * actual
            referencePower += expected * expected
            candidatePower += actual * actual
        }
        val correlation = dot / sqrt(referencePower * candidatePower)
        return JSONObject().put("samples", reference.size).put("peak_pcm_delta", peak).put("rms_pcm_delta", rms)
            .put("cosine_similarity", correlation.coerceIn(-1.0, 1.0))
    }

    private fun benchmarkBackend(root: File, args: Bundle): LamiQwenBenchmarkBackend = LamiQwenBenchmarkBackend(
        id = args.getString("qwenBackend") ?: "executorch-cpu",
        model = args.getString("qwenModel")?.let { benchmarkPath(root, it) },
        modelSha256 = args.getString("qwenModelSha256"),
        frames = args.getString("qwenFrames")?.toInt(),
        threads = args.getString("qwenThreads")?.toInt() ?: 2,
        runtimeDirectory = args.getString("qwenRuntimeDir")?.let { benchmarkPath(root, it) },
        backendLibrary = args.getString("qwenBackendLibrary")?.let { benchmarkPath(root, it) },
        profilePrefix = args.getString("qwenProfile")?.let { benchmarkPath(root, it) },
        htpHighPerformance = args.getString("qwenHtpHighPerformance") == "true",
    )

    private fun benchmarkCodes(root: File, args: Bundle): Pair<String, LongArray> {
        val input = benchmarkPath(root, args.getString("qwenCodes") ?: "fixed16-codes.i64le")
        val hash = sha256(input)
        assertEquals(args.getString("qwenCodesSha256"), hash)
        val bytes = ByteBuffer.wrap(input.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.remaining() % (16 * Long.SIZE_BYTES) == 0)
        val codes = LongArray(bytes.remaining() / Long.SIZE_BYTES) { bytes.long }
        require(codes.size / 16 in 2..256 && codes.all { it in 0L..2047L })
        return hash to codes
    }

    private fun benchmarkPath(root: File, name: String): File {
        val base = root.resolve("diagnostics/qwen-runtime").canonicalFile
        val path = base.resolve(name).canonicalFile
        require(path.toPath().startsWith(base.toPath()) && path != base) { "Invalid Qwen benchmark path" }
        return path
    }

    private fun writePcm(file: File, samples: FloatArray) {
        val bytes = ByteBuffer.allocate(samples.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asFloatBuffer().put(samples)
        file.writeBytes(bytes.array())
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val size = input.read(buffer)
                if (size == -1) break
                digest.update(buffer, 0, size)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
