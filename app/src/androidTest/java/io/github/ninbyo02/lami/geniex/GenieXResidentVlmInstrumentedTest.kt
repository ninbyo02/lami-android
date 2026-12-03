package io.github.ninbyo02.lami.geniex

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.VlmWrapper
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.SamplerConfig
import com.geniex.sdk.bean.VlmChatMessage
import com.geniex.sdk.bean.VlmContent
import com.geniex.sdk.bean.VlmCreateInput
import io.github.ninbyo02.lami.tts.LamiQwenAuditionRuntime
import io.github.ninbyo02.lami.tts.LamiQwenGpuBundle
import io.github.ninbyo02.lami.tts.playVoicePcm
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class GenieXResidentVlmInstrumentedTest {
    @Test
    fun compareFreshAndResetVisionContexts() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e genieXVlmReuse true", args.getString("genieXVlmReuse") == "true")
        val withQwen = args.getString("genieXVlmReuseWithQwen") == "true"
        val context = instrumentation.targetContext
        check(readGenieXDeviceCapabilities(context).npu) { "GenieX NPU is unavailable" }
        val root = context.filesDir.resolve("local_models/geniex").canonicalFile
        val pair = GenieXModelPair.BOLT
        val model = root.resolve("${pair.modelSha256}.gguf")
        val projector = listOf(
            root.resolve("${pair.modelSha256}-${pair.projectorSha256}.mmproj.gguf"),
            pair.projectorIn(root),
        ).firstOrNull { it.isFile && it.length() == pair.projectorBytes }
        checkNotNull(projector) { "The BOLT image projector is unavailable" }
        check(model.isFile && GgufModelPolicy.requireUsableModel(model, ComputeTarget.NPU))
        check(GgufModelPolicy.inspectProjector(projector)?.supportsImage == true)
        var initialized = false
        GenieXSdk.getInstance().init(context.applicationContext, object : GenieXSdk.InitCallback {
            override fun onSuccess() { initialized = true }
            override fun onFailure(reason: String) = Unit
        })
        check(initialized) { "GenieX initialization failed" }
        val config = VlmCreateInput(
            model_path = model.path, mmproj_path = projector.path, runtime_id = "llama_cpp",
            compute_unit = ComputeTarget.NPU.value,
            config = ModelConfig(nCtx = 4096, nThreads = 4, nThreadsBatch = 4, nBatch = 512, nUBatch = 256, nGpuLayers = -1),
        )

        fun report(row: JSONObject) = instrumentation.sendStatus(0, Bundle().apply {
            putString("geniex_vlm_reuse", row.put("pss_kib", processPssKib()).toString())
        })
        suspend fun open(): VlmWrapper = VlmWrapper.builder().vlmCreateInput(config).build().getOrThrow()

        val fixtures = Files.createTempDirectory(context.cacheDir.toPath(), "vlm-reuse-").toFile()
        try {
            val red = makeImage(fixtures.resolve("a.jpg"), Color.RED)
            val blue = makeImage(fixtures.resolve("b.jpg"), Color.BLUE)
            suspend fun measure(wrapper: VlmWrapper, image: File, trial: String, openMs: Long? = null, reset: Boolean = false): String {
                val started = SystemClock.elapsedRealtime()
                if (reset) check(wrapper.reset() == 0) { "GenieX VLM reset failed" }
                val ready = SystemClock.elapsedRealtime()
                val messages = arrayOf(VlmChatMessage(role = "user", contents = listOf(
                    VlmContent(type = "image", text = image.path),
                    VlmContent(type = "text", text = "中央の四角は何色ですか。「赤」か「青」の一語だけで答えてください。"),
                )))
                val template = wrapper.applyChatTemplate(messages, null, false, false).getOrThrow()
                val generation = wrapper.injectMediaPathsToConfig(messages, GenerationConfig(
                    maxTokens = 12,
                    samplerConfig = SamplerConfig(seed = 42, temperature = 0.1f, topK = 50, repetitionPenalty = 1.1f,
                        chatTemplateGrammar = template.chatTemplateGrammar),
                ))
                check(generation.imagePaths?.singleOrNull() == image.path)
                val text = StringBuilder()
                var firstTokenMs: Long? = null
                consumeGenieXStream(wrapper.generateStreamFlow(template.formattedText, generation), 12, {
                    wrapper.stopStream().getOrThrow()
                }) { token ->
                    if (firstTokenMs == null) firstTokenMs = SystemClock.elapsedRealtime() - ready
                    text.append(token)
                }
                val completed = SystemClock.elapsedRealtime()
                val response = text.toString()
                check(response.isNotBlank()) { "The fixture returned no text" }
                val sha = sha256(response.encodeToByteArray())
                report(JSONObject().put("trial", trial)
                    .put("open_ms", openMs ?: JSONObject.NULL).put("reset_ms", ready - started)
                    .put("first_token_ms", firstTokenMs).put("generate_ms", completed - ready)
                    .put("response_sha256", sha))
                return response
            }
            suspend fun fresh(image: File, trial: String): String {
                val started = SystemClock.elapsedRealtime()
                return open().use { measure(it, image, trial, openMs = SystemClock.elapsedRealtime() - started) }
            }
            report(JSONObject().put("trial", "before_open"))
            val freshRed = fresh(red, "fresh_a")
            val freshBlue = fresh(blue, "fresh_b")
            assertTrue("Fresh fixtures must distinguish the images", "赤" in freshRed && "青" in freshBlue && freshRed != freshBlue)
            val qwen = if (withQwen) openQwen(context.filesDir) else null
            try {
                val releasedPcm = qwen?.let {
                    it.prewarmWaveform { currentCoroutineContext().ensureActive() }
                    measureQwen(it, "qwen_vlm_released", ::report)
                }
                val started = SystemClock.elapsedRealtime()
                open().use { wrapper ->
                    val residentRed = measure(wrapper, red, "retained_a", openMs = SystemClock.elapsedRealtime() - started)
                    if (qwen != null) {
                        val retainedPcm = measureQwen(qwen, "qwen_vlm_retained", ::report)
                        assertTrue("PCM16 and sample count must match while the VLM is retained", retainedPcm == releasedPcm)
                    }
                    val residentBlue = measure(wrapper, blue, "retained_b", reset = true)
                    val repeatedRed = measure(wrapper, red, "retained_a_again", reset = true)
                    assertTrue("Fresh and retained responses must match for both images",
                        freshRed == residentRed && freshBlue == residentBlue && freshRed == repeatedRed)
                }
                report(JSONObject().put("trial", "after_close"))
            } finally {
                qwen?.close()
            }
            if (qwen != null) report(JSONObject().put("trial", "qwen_after_close"))
        } finally {
            fixtures.deleteRecursively()
        }
    }

    private suspend fun openQwen(files: File): LamiQwenAuditionRuntime = withContext(Dispatchers.IO) {
        val root = files.canonicalFile.resolve("local_models/tts_audition/qwen3")
        LamiQwenAuditionRuntime.open(
            directory = root.resolve("lami-cute"),
            openTalker = null,
            openPredictor = null,
            loadWaveformDecoder = false,
            gpuBundle = LamiQwenGpuBundle.read(root.resolve(LamiQwenGpuBundle.DIRECTORY_NAME)),
            preferBf16Predictor = true,
            manageWaveformResidency = true,
            allowStatefulWaveform = true,
            checkActive = { currentCoroutineContext().ensureActive() },
        )
    }

    private data class PcmResult(val samples: Int, val digest: String)

    private suspend fun measureQwen(
        qwen: LamiQwenAuditionRuntime,
        trial: String,
        report: (JSONObject) -> Unit,
    ): PcmResult {
        check(qwen.usesBf16Predictor) { "The BF16 Qwen Code Predictor is required" }
        val stateful = qwen.hasPreparedStatefulWaveform
        val beforePss = processPssKib()
        val audioStarted = CompletableDeferred<Long>()
        val captured = mutableListOf<FloatArray>()
        var firstPcmMs = -1L
        var synthesisMs = -1L
        var underruns = -1
        val started = SystemClock.elapsedRealtime()
        coroutineScope {
            val chunks = Channel<FloatArray>(capacity = 2)
            launch(Dispatchers.IO) {
                try {
                    qwen.streamSynthesis("こんにちは。", { currentCoroutineContext().ensureActive() }, true) { pcm ->
                        if (pcm.isNotEmpty()) {
                            if (firstPcmMs < 0L) firstPcmMs = SystemClock.elapsedRealtime() - started
                            captured += pcm
                            chunks.send(pcm)
                        }
                    }
                    synthesisMs = SystemClock.elapsedRealtime() - started
                } finally {
                    chunks.close()
                }
            }
            withContext(Dispatchers.IO) {
                playVoicePcm(chunks, audioStarted, output = null,
                    onTrackReady = { it.setVolume(0f) }, onTrackDrained = { underruns = it.underrunCount })
            }
        }
        val drained = SystemClock.elapsedRealtime() - started
        check(stateful == qwen.hasPreparedStatefulWaveform) { "Qwen changed waveform route during synthesis" }
        val samples = captured.sumOf { it.size }
        check(samples > 0 && audioStarted.isCompleted && underruns >= 0) { "Qwen PCM was not played" }
        val bytes = ByteBuffer.allocate(samples * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (chunk in captured) for (sample in chunk) bytes.putShort((sample * Short.MAX_VALUE).toInt().toShort())
        val result = PcmResult(samples, sha256(bytes.array()))
        report(JSONObject().put("trial", trial).put("stateful_waveform", stateful).put("bf16_predictor", true)
            .put("pss_before_kib", beforePss).put("samples", samples).put("pcm16_sha256", result.digest)
            .put("first_pcm_ms", firstPcmMs).put("first_audio_track_ms", audioStarted.await() - started)
            .put("synthesis_ms", synthesisMs).put("audio_track_drain_ms", drained).put("underruns", underruns))
        return result
    }

    private fun makeImage(file: File, color: Int): File {
        val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                drawRect(24f, 24f, 232f, 232f, Paint().apply { this.color = color })
            }
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            return file
        } finally {
            bitmap.recycle()
        }
    }

    private fun processPssKib(): Int = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
}
