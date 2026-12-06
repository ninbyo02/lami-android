package io.github.ninbyo02.lami.geniex

import android.os.Bundle
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.datastore.preferences.PreferencesProto
import androidx.test.platform.app.InstrumentationRegistry
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.SamplerConfig
import io.github.ninbyo02.lami.tts.QwenBenchmarkForeground
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Fixed-seed fresh/reset comparison checks the SDK contract used by ordinary chat residency. */
class GenieXResidentLlmInstrumentedTest {
    @Test
    fun closingTextResidencyAllowsTheSubmittedReplyToFinish() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e genieXTextClose true",
            InstrumentationRegistry.getArguments().getString("genieXTextClose") == "true")
        val context = instrumentation.targetContext
        val stored = context.filesDir.resolve("datastore/ollama_settings.preferences_pb").inputStream()
            .use { PreferencesProto.PreferenceMap.parseFrom(it) }
        val path = stored.getPreferencesOrThrow("geniex_selected_model_path").string
        val model = GenieXModel.fromJson(JSONObject(stored.getPreferencesOrThrow("geniex_models").string).getJSONObject(path))
        val route = GenieXRoute(model, ComputeTarget.NPU)
        val foreground = QwenBenchmarkForeground.launch(context)
        val client = GenieXClient(context)
        val startedAt = SystemClock.elapsedRealtime()
        val held = client.bindResidentText(route)
        val request = AtomicLong()
        val tokens = StringBuilder()
        fun trace(): String {
            val fd = instrumentation.uiAutomation.executeShellCommand("logcat -d -t 300 -v brief -s LamiLiveTiming:D")
            return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
        }
        try {
            withTimeout(45_000) {
                val preparing = Regex("geniex_session_prepare_start request_id=[0-9]+ elapsed_ms=([0-9]+)")
                while (preparing.findAll(trace()).none { it.groupValues[1].toLong() >= startedAt }) delay(30)
                coroutineScope {
                    val answer = async {
                        client.generateTraced(route, listOf(GenieXTurn("user",
                            "日本の四季の魅力を日本語で三文、八十字程度の本文だけで説明してください。")),
                            onRequestSubmitted = request::set, onToken = { tokens.append(it) })
                    }
                    val release = launch {
                        while (request.get() == 0L || "geniex_service_accepted request_id=${request.get()} " !in trace()) delay(30)
                        // Closing during model preparation must keep the submitted request alive.
                        held.close()
                    }
                    val result = answer.await()
                    release.join()
                    assertEquals(result, tokens.toString().trim())
                    assertTrue(result.codePointCount(0, result.length) > 20)
                    val id = request.get()
                    while ("geniex_session_released request_id=$id " !in trace()) delay(30)
                    assertTrue("Closing residency must not discard matching preparation",
                        "geniex_session_prepared_used request_id=$id " in trace())
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("geniex_text_close", JSONObject().put("reply_completed", true)
                            .put("prepared_model_used", true).put("model_released", true).toString())
                    })
                }
            }
        } finally {
            held.close()
            foreground.close()
        }
    }

    @Test
    fun resetMatchesFreshTextContexts() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e genieXTextReuse true",
            InstrumentationRegistry.getArguments().getString("genieXTextReuse") == "true")
        val context = instrumentation.targetContext
        val stored = context.filesDir.resolve("datastore/ollama_settings.preferences_pb").inputStream()
            .use { PreferencesProto.PreferenceMap.parseFrom(it) }
        val selected = stored.getPreferencesOrThrow("geniex_selected_model_path").string
        val model = GenieXModel.fromJson(JSONObject(stored.getPreferencesOrThrow("geniex_models").string).getJSONObject(selected))
        assertTrue(model.canRequestNpu && readGenieXDeviceCapabilities(context).npu)
        val originalSize = model.modelFile.length()
        val originalModified = model.modelFile.lastModified()
        val foreground = QwenBenchmarkForeground.launch(context)
        val rows = JSONArray()
        try {
            withTimeout(150_000) {
                var initialized = false
                GenieXSdk.getInstance().init(context.applicationContext, object : GenieXSdk.InitCallback {
                    override fun onSuccess() { initialized = true }
                    override fun onFailure(reason: String) = Unit
                })
                check(initialized)
                suspend fun open() = LlmWrapper.builder().llmCreateInput(LlmCreateInput(
                    model_path = selected, runtime_id = "llama_cpp", compute_unit = ComputeTarget.NPU.value,
                    config = ModelConfig(nCtx = 4096, nThreads = 4, nThreadsBatch = 4,
                        nBatch = 512, nUBatch = 256, nGpuLayers = -1),
                )).build().getOrThrow()
                suspend fun measure(engine: LlmWrapper, text: String, name: String, openMs: Long? = null, reset: Boolean = false): String {
                    val start = SystemClock.elapsedRealtime()
                    if (reset) assertEquals(0, engine.reset())
                    val ready = SystemClock.elapsedRealtime()
                    val template = engine.applyChatTemplate(arrayOf(ChatMessage("user",
                        "次の文字列だけをそのまま出力してください。説明や引用符は付けないでください：$text")), null, false).getOrThrow()
                    val answer = StringBuilder()
                    var firstToken = 0L
                    consumeGenieXStream(engine.generateStreamFlow(template.formattedText, config = GenerationConfig(
                        maxTokens = 24, samplerConfig = SamplerConfig(seed = 42, temperature = 0.1f,
                            topK = 50, repetitionPenalty = 1.1f, chatTemplateGrammar = template.chatTemplateGrammar),
                    )), 24, { engine.stopStream().getOrThrow() }) {
                        if (firstToken == 0L) firstToken = SystemClock.elapsedRealtime()
                        answer.append(it)
                    }
                    assertTrue("$name returned an unrelated response", text in answer.toString())
                    val row = JSONObject().put("trial", name).put("open_ms", openMs ?: JSONObject.NULL)
                        .put("reset_ms", ready - start).put("first_token_ms", firstToken - start)
                        .put("total_ms", SystemClock.elapsedRealtime() - start).put("response", answer.toString())
                        .put("pss_kib", Debug.getPss())
                    rows.put(row)
                    instrumentation.sendStatus(0, Bundle().apply { putString("geniex_text_reuse_trial", row.toString()) })
                    return answer.toString()
                }
                suspend fun fresh(text: String, name: String): String {
                    val start = SystemClock.elapsedRealtime()
                    return open().use { measure(it, text, name, openMs = SystemClock.elapsedRealtime() - start) }
                }
                val first = fresh("A731", "fresh_a")
                val second = fresh("B864", "fresh_b")
                val start = SystemClock.elapsedRealtime()
                open().use { engine ->
                    assertEquals(first, measure(engine, "A731", "resident_a", SystemClock.elapsedRealtime() - start))
                    assertEquals(second, measure(engine, "B864", "reset_b", reset = true))
                    assertEquals(first, measure(engine, "A731", "reset_a", reset = true))
                }
            }
        } finally {
            foreground.close()
            assertEquals(originalSize, model.modelFile.length())
            assertEquals(originalModified, model.modelFile.lastModified())
        }
        val directory = context.filesDir.resolve("diagnostics/geniex-text-reuse-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val result = JSONObject().put("trials", rows).put("fresh_reset_responses_equal", true)
        directory.resolve("report.json").writeText(result.toString(2))
        instrumentation.sendStatus(0, Bundle().apply {
            putString("geniex_text_reuse", result.put("directory", directory.path).toString())
        })
    }
}
