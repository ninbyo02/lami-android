package io.github.ninbyo02.lami.geniex

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.geniex.sdk.GenieXSdk
import io.github.ninbyo02.lami.tts.LamiResidentPcmSession
import io.github.ninbyo02.lami.tts.LamiSupertonicGpuBundle
import io.github.ninbyo02.lami.tts.LamiSupertonicNpuBundle
import io.github.ninbyo02.lami.tts.QwenBenchmarkForeground
import io.github.ninbyo02.lami.tts.supertonicAuditionModels
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Backend and resource-contention experiment. This deliberately excludes AudioTrack and UI latency.
 * The two-device probe keeps model weights on the primary device, instead of splitting layers.
 * Failed placements are recorded as unsupported, never counted as successful fallback. */
class GenieXBackendMatrixInstrumentedTest {
    @Test
    fun fixedPromptAndOptionalConcurrentLight5() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e backendMatrix true", args.getString("backendMatrix") == "true")
        val context = instrumentation.targetContext
        val tts = args.getString("backendMatrixTts") ?: "none"
        require(tts in setOf("none", "fp32-cpu", "gpu", "npu", "int8-cpu"))
        val modes = (args.getString("backendMatrixModes") ?: "npu,npu-gpu,gpu,gpu-npu,cpu").split(',')
        require(modes.all { it in setOf("npu", "npu-gpu", "gpu", "gpu-npu", "cpu") })
        val repeats = (args.getString("backendMatrixRepeats") ?: "3").toInt().also { require(it in 1..5) }
        val maximum = (args.getString("backendMatrixTokens") ?: "48").toInt().also { require(it in 8..128) }
        val gpuLayers = (args.getString("backendMatrixGpuLayers") ?: "4").toInt()
        require(gpuLayers in setOf(4, 8, 12, 16) && (gpuLayers == 4 || modes == listOf("gpu")))
        val placement = args.getString("backendMatrixPlacement") == "true"
        require(!placement || tts == "none")
        val model = context.filesDir.resolve("local_models/geniex/$BOLT")
        check(model.isFile)
        val originalSize = model.length()
        val originalDate = model.lastModified()
        val folder = context.filesDir.resolve("diagnostics/backend-matrix/${SystemClock.elapsedRealtime()}-$tts")
        check(folder.mkdirs())
        val rows = JSONArray()
        val foreground = QwenBenchmarkForeground.launch(context)
        var session: LamiResidentPcmSession? = null
        try {
            var initialized = false
            GenieXSdk.getInstance().init(context.applicationContext, object : GenieXSdk.InitCallback {
                override fun onSuccess() { initialized = true }
                override fun onFailure(reason: String) { error(reason) }
            })
            check(initialized)
            val runtimeHash = withContext(Dispatchers.IO) {
                val digest = MessageDigest.getInstance("SHA-256")
                File(context.applicationInfo.nativeLibraryDir, "libllama.so").inputStream().use { input ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val size = input.read(buffer)
                        if (size < 0) break
                        digest.update(buffer, 0, size)
                    }
                }
                digest.digest().toHexString()
            }
            check(runtimeHash == PINNED_LLAMA_SHA256) { "Installed llama.cpp differs from the probe's pinned ABI" }
            System.load(context.filesDir.resolve("diagnostics/backend-matrix/liblami_backend_probe.so").absolutePath)
            if (tts != "none") {
                val selectedId = when (tts) {
                    "int8-cpu" -> LamiSupertonicNpuBundle.CPU_MODEL_ID
                    "npu" -> LamiSupertonicNpuBundle.MODEL_ID
                    else -> LamiSupertonicGpuBundle.MODEL_ID
                }
                val voice = supertonicAuditionModels(context, normalChatPlayback = false,
                    numThreads = 6, preparedPhraseCacheEnabled = false, profileStages = true,
                    generationStepsOverride = 5, generationSeedOverride = 42, gpuAccelerationEnabled = tts == "gpu")
                    .single { it.id == selectedId }
                check(voice.unavailableReason == null) { voice.unavailableReason.orEmpty() }
                val active = voice.open().also { session = it }
                withTimeout(90_000) {
                    do { active.prewarm(); if (active.hasPendingPrewarm) delay(100) } while (active.hasPendingPrewarm)
                }
                active.stream(SPEECH) { }
            }
            status("backend_matrix_ready", JSONObject().put("folder", folder.absolutePath).put("tts", tts))
            for ((index, mode) in modes.withIndex()) {
                foreground.showProgress("${index + 1}/${modes.size}  $mode / $tts",
                    title = "LLM / Light5 構成比較", estimatedDuration = "全体で約15分です。")
                foreground.requireVisible()
                var native: Long? = null
                try {
                    val handle = withContext(Dispatchers.IO) {
                        GgufBackendProbe.open(context.applicationInfo.nativeLibraryDir, model.absolutePath, mode,
                            if (mode.startsWith("gpu")) gpuLayers else -1, placement)
                    }.also { native = it }
                    if (!placement) withContext(Dispatchers.IO) { GgufBackendProbe.generate(handle, PROMPT, 8, null) }
                    repeat(if (placement) 1 else repeats) { trial ->
                        foreground.requireVisible()
                        val before = deviceState(context)
                        val began = SystemClock.elapsedRealtime()
                        Log.i("LamiBackendMatrix", "trial_begin mode=$mode tts=$tts trial=${trial + 1}")
                        val latch = CountDownLatch(1)
                        val row = coroutineScope {
                            val generation = async(Dispatchers.IO) {
                                JSONObject(GgufBackendProbe.generate(handle, PROMPT, if (placement) 8 else maximum, latch).decodeToString())
                            }
                            val speech = session?.let { active -> async(Dispatchers.Default) {
                                check(withContext(Dispatchers.IO) { latch.await(30, TimeUnit.SECONDS) }) { "LLM produced no first token" }
                                val started = SystemClock.elapsedRealtime()
                                var first: Long? = null
                                var frames = 0
                                var clipped = 0
                                var peak = 0f
                                val digest = MessageDigest.getInstance("SHA-256")
                                active.stream(SPEECH) { pcm ->
                                    if (first == null) first = SystemClock.elapsedRealtime()
                                    val bytes = ByteBuffer.allocate(pcm.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                                    for (sample in pcm) {
                                        check(sample.isFinite())
                                        if (kotlin.math.abs(sample) >= 1f) clipped++
                                        peak = maxOf(peak, kotlin.math.abs(sample)); bytes.putFloat(sample)
                                    }
                                    digest.update(bytes.array()); frames += pcm.size
                                }
                                JSONObject().put("start_from_llm_ms", started - began).put("first_pcm_ms", first?.minus(started))
                                    .put("all_pcm_ms", SystemClock.elapsedRealtime() - started).put("frames", frames)
                                    .put("clipped_samples", clipped).put("peak", peak).put("float32_sha256", digest.digest().toHexString())
                            } }
                            generation.await().put("speech", speech?.await() ?: JSONObject.NULL)
                        }
                        check(row.getInt("output_tokens") > 0)
                        row.put("trial", trial + 1).put("tts_requested", tts).put("placement_logging", placement).put("supported", true)
                            .put("scope", "backend_contention_probe_not_audiotrack_or_chat_ui")
                            .put("primary_weight_split", "1,0").put("gpu_weight_layers", if (mode.startsWith("gpu")) gpuLayers else JSONObject.NULL)
                            .put("before", before).put("after", deviceState(context)).put("foreground", foreground.requireVisible())
                        rows.put(row)
                        Log.i("LamiBackendMatrix", "trial_end mode=$mode tts=$tts trial=${trial + 1}")
                        folder.resolve("report.json").writeText(rows.toString(2))
                        status("backend_matrix_trial", row)
                        delay(500)
                    }
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    foreground.requireVisible()
                    val row = JSONObject().put("mode", mode).put("tts_requested", tts).put("supported", false)
                        .put("error", "${failure.javaClass.simpleName}: ${failure.message}")
                    rows.put(row)
                    folder.resolve("report.json").writeText(rows.toString(2))
                    status("backend_matrix_unsupported", row)
                } finally {
                    val handle = native
                    if (handle != null) withContext(NonCancellable + Dispatchers.IO) { GgufBackendProbe.close(handle) }
                }
            }
            check(model.length() == originalSize && model.lastModified() == originalDate)
            status("backend_matrix_complete", JSONObject().put("folder", folder.absolutePath).put("rows", rows.length()))
        } finally {
            withContext(NonCancellable) { session?.close() }
            foreground.close()
        }
    }

    private fun deviceState(context: Context) = JSONObject().put("pss_kib", Debug.getPss())
        .put("thermal_status", context.getSystemService(PowerManager::class.java).currentThermalStatus)
        .put("battery_tenths_c", context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1))

    private fun status(key: String, row: JSONObject) = InstrumentationRegistry.getInstrumentation()
        .sendStatus(0, Bundle().apply { putString(key, row.toString()) })

    companion object {
        private const val BOLT = "576045a32183bd9945ecf4b7b007592da8eaa9f277beb7de566101571b1b6628.gguf"
        private const val PINNED_LLAMA_SHA256 = "adda8c9e4f5acb29a6dd32274732543bc5ad524c69fa291ccb23b29341b58bfe"
        private const val PROMPT = "朝の散歩の良いところを、日本語で短い四文にまとめてください。箇条書きや見出しは使わず、各文を句点で終えてください。"
        private const val SPEECH = "おはようございます。今日は、近くの公園をゆっくり散歩してみましょう。"
    }
}

internal object GgufBackendProbe {
    external fun open(directory: String, model: String, mode: String, layers: Int, placement: Boolean): Long
    external fun generate(handle: Long, prompt: String, maximum: Int, firstToken: CountDownLatch?): ByteArray
    external fun close(handle: Long)
}
