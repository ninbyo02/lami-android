package io.github.ninbyo02.lami.tts

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiQwenBf16HeldOutInstrumentedTest {
    @Test
    @Suppress("DEPRECATION")
    fun captureHeldOutJapaneseSpeech() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val mode = arguments.getString("qwenBf16HeldOut")
        assumeTrue("Pass -e qwenBf16HeldOut delta or bf16-core", mode != null)
        require(mode == "delta" || mode == "bf16-core")
        assumeTrue("Requires SM8750 arm64",
            Build.SOC_MODEL.equals("SM8750", ignoreCase = true) && "arm64-v8a" in Build.SUPPORTED_ABIS)
        val libraryHash = if (mode == "bf16-core") {
            requireNotNull(arguments.getString("qwenBf16LibrarySha256")) {
                "Pass the SHA-256 of the separately built BF16 diagnostic library"
            }.also { require(it.matches(Regex("[a-f0-9]{64}"))) }
        } else {
            null
        }
        val threads = arguments.getString("qwenPredictorThreads")?.toInt() ?: 4
        require(threads in 1..4)
        val index = arguments.getString("qwenBf16HeldOutIndex")?.toInt() ?: 0
        val fixture = FIXTURES[index]
        val collectMemory = arguments.getString("qwenBf16MemoryDiagnostics") == "true"
        val skipGpuWaveform = arguments.getString("qwenBf16SkipGpuWaveform") == "true"
        require(!skipGpuWaveform || fixture.frames > LamiQwenGpuBundle.WAVEFORM_FRAMES)
        val context = instrumentation.targetContext
        val power = context.getSystemService(PowerManager::class.java)
        val wake = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:QwenBf16HeldOut")
        wake.acquire(180_000L)
        try {
            withTimeout(180_000L) {
                val checkActive: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
                measure(context, libraryHash, threads, fixture, collectMemory, skipGpuWaveform, checkActive) { report ->
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("qwen_bf16_held_out", report.put("mode", mode).toString())
                    })
                }
            }
        } finally {
            if (wake.isHeld) wake.release()
        }
    }

    private suspend fun measure(
        context: Context,
        libraryHash: String?,
        threads: Int,
        fixture: Fixture,
        collectMemory: Boolean,
        skipGpuWaveform: Boolean,
        checkActive: suspend () -> Unit,
        report: (JSONObject) -> Unit,
    ) {
        val snapshot = if (collectMemory) ::reportMemory else null
        if (collectMemory) {
            sendMemoryReport(JSONObject().put("stage", "configuration")
                .put("low_memory_report_supported", ActivityManager.isLowMemoryKillReportSupported())
                .put("skip_gpu_waveform", skipGpuWaveform))
        }
        val files = context.filesDir.canonicalFile
        val modelRoot = files.resolve("local_models/tts_audition/qwen3")
        val diagnostic = if (libraryHash == null) null else files.resolve(LamiQwenBf16DiagnosticStage.DIRECTORY)
        if (diagnostic != null) verifyDiagnosticAssets(diagnostic, checkNotNull(libraryHash), checkActive)
        snapshot?.invoke("runtime_open_start")
        val runtime = LamiQwenAuditionRuntime.open(
            directory = modelRoot.resolve("lami-cute"),
            openTalker = null,
            openPredictor = null,
            loadWaveformDecoder = false,
            gpuBundle = LamiQwenGpuBundle.read(modelRoot.resolve(LamiQwenGpuBundle.DIRECTORY_NAME)),
            useDeltaPredictor = diagnostic == null,
            diagnosticPredictorThreads = threads,
            openDiagnosticPredictor = diagnostic?.let { directory ->
                { manifest -> LamiQwenBf16DiagnosticStage(directory, manifest, threads) }
            },
            skipDiagnosticGpuWaveform = skipGpuWaveform,
            checkActive = checkActive,
        )
        try {
            snapshot?.invoke("runtime_open_end")
            check(runtime.usesDeltaPredictor == (diagnostic == null))
            checkActive()
            val text = fixture.text
            check(runtime.split(text) == listOf(text)) { "Use one production text chunk per fixture" }
            val started = SystemClock.elapsedRealtime()
            val codes = runtime.generateAudioCodes(text, checkActive = checkActive)
            val codecMs = SystemClock.elapsedRealtime() - started
            val frames = codes.size / CODEBOOKS
            val codec = ByteBuffer.allocate(codes.size * Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            for (code in codes) codec.putLong(code)
            val codecHash = sha256(codec.array())
            report(JSONObject().put("stage", "codec").put("text", text).put("frames", frames)
                .put("codec_sha256", codecHash).put("elapsed_ms", codecMs))
            assertEquals(fixture.frames * CODEBOOKS, codes.size)
            assertEquals("FP32 codec for $text", fixture.codecHash, codecHash)
            snapshot?.invoke("codec_end")
            val samples = runtime.decodeAudioCodes(codes, snapshot?.let { reportStage ->
                { stage -> reportStage("cpu_waveform_${stage.name.lowercase()}") }
            })
            val elapsedMs = SystemClock.elapsedRealtime() - started
            val pcm = ByteBuffer.allocate(samples.size * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in samples) pcm.putShort((sample * Short.MAX_VALUE).toInt().toShort())
            val pcmHash = sha256(pcm.array())
            report(JSONObject().put("stage", "pcm16").put("text", text).put("samples", samples.size)
                .put("pcm16_sha256", pcmHash).put("elapsed_ms", elapsedMs))
            assertEquals(frames * LamiQwenBundleContract.SAMPLES_PER_FRAME, samples.size)
            assertEquals("FP32 PCM16 for $text", fixture.pcmHash, pcmHash)
        } finally {
            runtime.close()
            snapshot?.invoke("runtime_closed")
        }
    }

    private fun reportMemory(stage: String) {
        val report = JSONObject().put("stage", stage)
        File("/proc/self/status").forEachLine { line ->
            val field = line.substringBefore(':')
            if (field in MEMORY_FIELDS) report.put(field, line.substringAfter(':').trim().substringBefore(' ').toLong())
        }
        val oomScore = runCatching { File("/proc/self/oom_score_adj").readText().trim() }.getOrDefault("unavailable")
        sendMemoryReport(report.put("oom_score_adj", oomScore))
    }

    private fun sendMemoryReport(report: JSONObject) {
        val message = report.put("pid", Process.myPid()).put("elapsed_ms", SystemClock.elapsedRealtime()).toString()
        Log.i(MEMORY_TAG, message)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("qwen_bf16_memory", message)
        })
    }

    private suspend fun verifyDiagnosticAssets(directory: File, libraryHash: String, checkActive: suspend () -> Unit) {
        val assets = mapOf(
            directory.resolve(LamiQwenBf16DiagnosticStage.MODEL) to LamiQwenBf16DiagnosticStage.MODEL_SHA256,
            directory.resolve("liblami_qwen_bf16_diagnostic.so") to libraryHash,
        )
        require(assets.keys.all { it.isFile && it == it.canonicalFile })
        verifyQwenAssets(directory, assets, checkActive)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private data class Fixture(val text: String, val frames: Int, val codecHash: String, val pcmHash: String)

    private companion object {
        const val CODEBOOKS = 16
        const val MEMORY_TAG = "LamiQwenBf16Memory"
        val MEMORY_FIELDS = setOf("VmHWM", "VmRSS", "RssAnon", "RssFile", "RssShmem", "VmSwap", "Threads")
        val FIXTURES = listOf(
            Fixture("窓を開けてもいいですか？", 25,
                "a5019ed3555b53b58c19ec560277366366367b98539842496fd480c1228edd1a",
                "0b3960bc3e90fcc9ae6c569f8a1e31de917e1b25bc471333ea3f91c2edc353e8"),
            Fixture("雨が降りそうなので、折りたたみ傘を持って出かけましょう。", 55,
                "782de56e99f649ff7b54dcf3c04c7c2614692c906e44072af15ff3da00587a79",
                "966f9dd1c6e72d766d14a17bf13e10cafbad023c97cc84b4211f5498dc8c6134"),
            Fixture("明日の午後三時にお待ちしています。", 35,
                "94689ade3cfbbc845a144bad24e35d277b7b7920cf7d29bae7f0134456e19bc4",
                "b1ffcbf1656151dd92c2e70634c683a411560ac2f5f2348a2b57efd28634d78c"),
        )
    }
}
