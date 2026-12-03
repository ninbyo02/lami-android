package io.github.ninbyo02.lami.tts

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiQwenGpuProductionInstrumentedTest {
    @Test
    fun selectedModelPrewarmsAndStreamsPublishedAudio() = runBlocking {
        val context = targetContext("qwenGpuProduction")
        withScreenAwake(context) {
            val model = qwenAuditionModels(context, allowStatefulWaveform = false)
                .single { it.id == QWEN_LAMI_GPU_VOICE_MODEL_ID }
            assertNull(model.unavailableReason, model.unavailableReason)
            val session = model.open()
            try {
                val prewarmStarted = SystemClock.elapsedRealtime()
                session.prewarm()
                val prewarmMs = SystemClock.elapsedRealtime() - prewarmStarted
                assertPublishedSpeech(session, "こんにちは。", 28_800, HELLO_PCM_SHA256, prewarmMs)
                assertPublishedSpeech(session, LONG_TEXT, 105_600, LONG_PCM_SHA256, prewarmMs)
                assertPublishedSpeech(session, "こんにちは。ラミィがお手伝いします。", 67_200, FULL_PCM_SHA256, prewarmMs)
            } finally {
                withContext(NonCancellable) { session.close() }
            }
        }
    }

    @Test
    fun optimizedPredictorPreservesCodecAndPcmAcrossWaveformRoutes() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e qwenGpuBf16Production auto, stock or auto-fallback",
            arguments.containsKey("qwenGpuBf16Production"))
        val mode = requireNotNull(arguments.getString("qwenGpuBf16Production"))
        require(mode in setOf("auto", "stock", "auto-fallback"))
        val profilePredictor = arguments.getString("qwenGpuBf16ProfilePredictor") == "true"
        val context = sm8750Context()
        val expectBf16 = mode == "auto"
        withScreenAwake(context) {
            withTimeout(180_000L) {
                val modelDirectory = context.filesDir.canonicalFile.resolve("local_models/tts_audition/qwen3")
                val checkActive: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
                reportMemory(mode, "open_start")
                val openStarted = SystemClock.elapsedRealtime()
                val runtime = LamiQwenAuditionRuntime.open(
                    directory = modelDirectory.resolve("lami-cute"),
                    openTalker = null,
                    openPredictor = null,
                    loadWaveformDecoder = false,
                    gpuBundle = LamiQwenGpuBundle.read(modelDirectory.resolve(LamiQwenGpuBundle.DIRECTORY_NAME)),
                    preferBf16Predictor = mode != "stock",
                    manageWaveformResidency = true,
                    checkActive = checkActive,
                )
                try {
                    val openMs = SystemClock.elapsedRealtime() - openStarted
                    reportMemory(mode, "open_end")
                    sendReport("qwen_gpu_bf16_production", JSONObject().put("mode", mode)
                        .put("stage", "open").put("open_ms", openMs)
                        .put("bf16_predictor", runtime.usesBf16Predictor)
                        .put("delta_predictor", runtime.usesDeltaPredictor))
                    assertEquals("Expected predictor for $mode", expectBf16, runtime.usesBf16Predictor)
                    if (!expectBf16) assertTrue("$mode requires the FP32 delta predictor", runtime.usesDeltaPredictor)
                    assertNull("Waveform decoder should be loaded on demand", runtime.residentWaveformRoute)
                    for ((index, fixture) in listOf(SHORT_FIXTURE, LONG_FIXTURE, SHORT_FIXTURE).withIndex()) {
                        assertExactCodecAndWaveform(runtime, fixture, mode, index + 1, profilePredictor, checkActive)
                    }
                } finally {
                    runtime.close()
                    reportMemory(mode, "closed")
                }
            }
        }
    }

    private suspend fun assertExactCodecAndWaveform(
        runtime: LamiQwenAuditionRuntime,
        fixture: Fixture,
        mode: String,
        round: Int,
        profilePredictor: Boolean,
        checkActive: suspend () -> Unit,
    ) {
        assertEquals("Expected one production chunk", listOf(fixture.text), runtime.split(fixture.text))
        var talkerNanos = 0L
        var predictorNanos = 0L
        var predictorTiming: LamiQwenPredictorTiming? = null
        val onCodeTiming: ((Long, Long) -> Unit)? = if (profilePredictor) {
            { talker, predictor ->
                talkerNanos = talker
                predictorNanos = predictor
            }
        } else null
        val onPredictorTiming: ((LamiQwenPredictorTiming) -> Unit)? = if (profilePredictor) {
            { predictorTiming = it }
        } else null
        val codecStarted = SystemClock.elapsedRealtime()
        val codes = runtime.generateAudioCodes(
            fixture.text, onCodeTiming = onCodeTiming, onPredictorTiming = onPredictorTiming, checkActive = checkActive,
        )
        val codecMs = SystemClock.elapsedRealtime() - codecStarted
        val codecHash = codecSha256(codes)
        val codecReport = JSONObject().put("mode", mode)
            .put("round", round).put("stage", "codec").put("codec_ms", codecMs)
            .put("frames", codes.size / CODEBOOKS).put("codec_sha256", codecHash)
        if (profilePredictor) {
            val timing = checkNotNull(predictorTiming)
            codecReport.put("talker_ms", talkerNanos / 1e6).put("predictor_ms", predictorNanos / 1e6)
                .put("predictor_forward_ms", timing.forwardNanos / 1e6)
                .put("predictor_head_ms", timing.headNanos / 1e6)
                .put("predictor_sample_ms", timing.sampleNanos / 1e6)
                .put("predictor_embedding_ms", timing.embeddingNanos / 1e6)
        }
        sendReport("qwen_gpu_bf16_production", codecReport)
        assertEquals("Round $round codec count", fixture.frames * CODEBOOKS, codes.size)
        assertEquals("Round $round FP32 codec", fixture.codecHash, codecHash)
        reportMemory(mode, "codec_end", round, runtime.residentWaveformRoute)

        val cpuStages = mutableListOf<LamiQwenCpuWaveformStage>()
        val waveformStarted = SystemClock.elapsedRealtime()
        val samples = runtime.decodeAudioCodes(codes, onCpuStage = { stage ->
            cpuStages += stage
            val route = runtime.residentWaveformRoute
            reportMemory(mode, "cpu_waveform_${stage.name.lowercase()}", round, route)
            when (stage) {
                LamiQwenCpuWaveformStage.LOAD_START ->
                    assertNull("GPU waveform must be released before the CPU decoder loads", route)
                LamiQwenCpuWaveformStage.FORWARD_START ->
                    assertEquals(LamiQwenWaveformRoute.CPU, route)
                else -> Unit
            }
        })
        val waveformMs = SystemClock.elapsedRealtime() - waveformStarted
        val pcmHash = pcm16Sha256(samples)
        val route = runtime.residentWaveformRoute
        reportMemory(mode, "waveform_end", round, route)
        sendReport("qwen_gpu_bf16_production", JSONObject().put("mode", mode)
            .put("round", round).put("stage", "pcm16").put("pcm16_sha256", pcmHash)
            .put("samples", samples.size).put("waveform_ms", waveformMs)
            .put("waveform_route", route?.name ?: JSONObject.NULL)
            .put("cpu_waveform_stages", cpuStages.joinToString(",") { it.name }))
        assertEquals("Round $round waveform route", fixture.waveformRoute, route)
        assertEquals("Round $round PCM length", fixture.frames * LamiQwenBundleContract.SAMPLES_PER_FRAME, samples.size)
        assertEquals("Round $round FP32 PCM16", fixture.pcmHash, pcmHash)
        val expectedCpuStages = if (fixture.waveformRoute == LamiQwenWaveformRoute.CPU) {
            LamiQwenCpuWaveformStage.entries.toList()
        } else {
            emptyList()
        }
        assertEquals("Round $round CPU waveform stages", expectedCpuStages, cpuStages)
    }

    @Test
    fun longerCodecSequenceUsesUnmodifiedCpuWaveform() = runBlocking {
        val context = targetContext("qwenGpuWaveformFallback")
        withScreenAwake(context) {
            val modelDirectory = context.filesDir.canonicalFile.resolve("local_models/tts_audition/qwen3")
            val managedDirectory = modelDirectory.resolve("lami-cute")
            val directory = if (managedDirectory.isDirectory) managedDirectory
                else context.filesDir.canonicalFile.resolve("local_models/lami_tts/prepared_hai")
            val gpuBundle = LamiQwenGpuBundle.read(modelDirectory.resolve(LamiQwenGpuBundle.DIRECTORY_NAME))
            val checkActive: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
            val optimized = LamiQwenAuditionRuntime.open(
                directory = directory,
                openTalker = null,
                openPredictor = null,
                loadWaveformDecoder = false,
                gpuBundle = gpuBundle,
                checkActive = checkActive,
            )
            val fallbackFrames = LamiQwenGpuBundle.WAVEFORM_FRAMES + 1
            val codes: LongArray
            val fallback: FloatArray
            try {
                val shortCodes = optimized.generateAudioCodes("こんにちは。", checkActive = checkActive)
                val shortFrames = shortCodes.size / CODEBOOKS
                assertEquals(15 * CODEBOOKS, shortCodes.size)
                codes = LongArray(fallbackFrames * CODEBOOKS) { index ->
                    val book = index / fallbackFrames
                    val frame = index % fallbackFrames
                    shortCodes[book * shortFrames + frame % shortFrames]
                }
                fallback = optimized.decodeAudioCodes(codes)
                assertEquals(fallbackFrames * LamiQwenBundleContract.SAMPLES_PER_FRAME, fallback.size)
                assertEquals(HELLO_PCM_SHA256, pcm16Sha256(optimized.decodeAudioCodes(shortCodes)))
            } finally {
                optimized.close()
            }
            val reference = LamiQwenAuditionRuntime.open(directory, checkActive)
            try {
                assertArrayEquals(reference.decodeAudioCodes(codes), fallback, 0f)
                sendReport("qwen_gpu_waveform_fallback", JSONObject()
                    .put("frames", fallbackFrames).put("samples", fallback.size).put("matches_cpu", true))
            } finally {
                reference.close()
            }
        }
    }

    private suspend fun assertPublishedSpeech(
        session: LamiResidentPcmSession,
        text: String,
        expectedSamples: Int,
        expectedHash: String,
        prewarmMs: Long,
    ) {
        val started = SystemClock.elapsedRealtime()
        val pcm = mutableListOf<FloatArray>()
        var firstPcmMs = -1L
        session.stream(text) { samples ->
            if (pcm.isEmpty()) firstPcmMs = SystemClock.elapsedRealtime() - started
            pcm += samples
        }
        val totalMs = SystemClock.elapsedRealtime() - started
        assertEquals("Expected one emitted PCM chunk for $text", 1, pcm.size)
        val samples = pcm.single()
        val hash = pcm16Sha256(samples)
        sendReport("qwen_gpu_production", JSONObject().put("text", text).put("samples", samples.size)
            .put("pcm16_sha256", hash).put("prewarm_ms", prewarmMs)
            .put("first_pcm_ms", firstPcmMs).put("total_ms", totalMs))
        assertTrue("First PCM timing was not recorded", firstPcmMs >= 0)
        assertEquals("Unexpected PCM length for $text", expectedSamples, samples.size)
        assertEquals("PCM differs from the Voice Lab reference for $text", expectedHash, hash)
    }

    private fun targetContext(flag: String): Context {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e $flag true to run the SM8750 Qwen GPU test", args.getString(flag) == "true")
        return sm8750Context()
    }

    private fun sm8750Context(): Context {
        assumeTrue("Requires an SM8750 arm64 device", Build.SOC_MODEL.equals("SM8750", ignoreCase = true) &&
            "arm64-v8a" in Build.SUPPORTED_ABIS)
        return InstrumentationRegistry.getInstrumentation().targetContext
    }

    @Suppress("DEPRECATION")
    private suspend fun withScreenAwake(context: Context, block: suspend () -> Unit) {
        val power = context.getSystemService(PowerManager::class.java)
        val lock = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:QwenGpuProductionTest")
        lock.acquire(5 * 60_000L)
        try {
            block()
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private fun pcm16Sha256(samples: FloatArray): String {
        val bytes = ByteBuffer.allocate(samples.size * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) bytes.putShort((sample * Short.MAX_VALUE).toInt().toShort())
        return sha256(bytes.array())
    }

    private fun codecSha256(codes: LongArray): String {
        val bytes = ByteBuffer.allocate(codes.size * Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (code in codes) bytes.putLong(code)
        return sha256(bytes.array())
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun reportMemory(mode: String, stage: String, round: Int? = null, route: LamiQwenWaveformRoute? = null) {
        val report = JSONObject().put("mode", mode).put("stage", stage).put("round", round ?: JSONObject.NULL)
            .put("pid", Process.myPid()).put("elapsed_ms", SystemClock.elapsedRealtime())
            .put("waveform_route", route?.name ?: JSONObject.NULL)
        File("/proc/self/status").forEachLine { line ->
            val field = line.substringBefore(':')
            if (field in MEMORY_FIELDS) {
                line.substringAfter(':').trim().substringBefore(' ').toLongOrNull()?.let { report.put(field, it) }
            }
        }
        sendReport("qwen_gpu_bf16_production_memory", report)
    }

    private fun sendReport(key: String, report: JSONObject) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString(key, report.toString()) })
    }

    private data class Fixture(
        val text: String,
        val frames: Int,
        val codecHash: String,
        val pcmHash: String,
        val waveformRoute: LamiQwenWaveformRoute,
    )

    private companion object {
        const val CODEBOOKS = 16
        const val HELLO_PCM_SHA256 = "6194d46ecc6e81cf44f467e086c1cb1e670cd86212d832154b44b433212a6ea0"
        const val FULL_PCM_SHA256 = "d3874b675b677dd156adc88f2e24b319f64284bd0ecdc7a42852e098f6656690"
        const val LONG_TEXT = "雨が降りそうなので、折りたたみ傘を持って出かけましょう。"
        const val LONG_PCM_SHA256 = "966f9dd1c6e72d766d14a17bf13e10cafbad023c97cc84b4211f5498dc8c6134"
        val SHORT_FIXTURE = Fixture("こんにちは。", 15,
            "cd31a3a5de3a49bcc2ae90ced17fc3e35e62e71ba05d36ed19afb79e222841fb",
            HELLO_PCM_SHA256, LamiQwenWaveformRoute.GPU)
        val LONG_FIXTURE = Fixture(LONG_TEXT, 55,
            "782de56e99f649ff7b54dcf3c04c7c2614692c906e44072af15ff3da00587a79",
            LONG_PCM_SHA256, LamiQwenWaveformRoute.CPU)
        val MEMORY_FIELDS = setOf("VmHWM", "VmRSS", "RssAnon", "RssFile", "RssShmem", "VmSwap")
    }
}
