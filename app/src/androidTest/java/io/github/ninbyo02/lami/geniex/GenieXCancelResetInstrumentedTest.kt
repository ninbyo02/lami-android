package io.github.ninbyo02.lami.geniex

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.SamplerConfig
import io.github.ninbyo02.lami.tts.QwenBenchmarkForeground
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Checks that the pinned SDK stops its native producer and resets a cancelled context cleanly. */
class GenieXCancelResetInstrumentedTest {
    @Test fun stoppedTextContextsMatchFreshContexts() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e genieXCancelReset true", InstrumentationRegistry.getArguments().getString("genieXCancelReset") == "true")
        val context = instrumentation.targetContext
        val foreground = QwenBenchmarkForeground.launch(context)
        val file = context.filesDir.resolve("local_models/geniex/576045a32183bd9945ecf4b7b007592da8eaa9f277beb7de566101571b1b6628.gguf")
        assertTrue(GgufModelPolicy.requireUsableModel(file, ComputeTarget.NPU))
        try {
            withTimeout(120_000) {
                var initialized = false
                GenieXSdk.getInstance().init(context, object : GenieXSdk.InitCallback {
                    override fun onSuccess() { initialized = true }
                    override fun onFailure(reason: String) = Unit
                })
                check(initialized)
                suspend fun open() = LlmWrapper.builder().llmCreateInput(LlmCreateInput(
                    model_path = file.path, runtime_id = "llama_cpp", compute_unit = "npu",
                    config = ModelConfig(nCtx = 4096, nThreads = 4, nThreadsBatch = 4, nBatch = 512, nUBatch = 256, nGpuLayers = -1),
                )).build().getOrThrow()
                suspend fun generate(engine: LlmWrapper, prompt: String, onToken: (String) -> Unit): String {
                    val template = engine.applyChatTemplate(arrayOf(ChatMessage("user", prompt)), null, false).getOrThrow()
                    val text = StringBuilder()
                    consumeGenieXStream(engine.generateStreamFlow(template.formattedText, config = GenerationConfig(
                        maxTokens = 256, samplerConfig = SamplerConfig(seed = 42, temperature = 0.1f, topK = 50,
                            repetitionPenalty = 1.1f, chatTemplateGrammar = template.chatTemplateGrammar),
                    )), 256, { engine.stopStream().getOrThrow() }) { text.append(it); onToken(it) }
                    return text.toString()
                }
                val targets = listOf("朝の空は青いです。", "温かいお茶を飲みます。", "今日はゆっくり休みます。")
                val restored = mutableListOf<String>()
                val stops = mutableListOf<Long>()
                open().use { engine ->
                    for (target in targets) {
                        coroutineScope {
                            val flowing = CompletableDeferred<Unit>()
                            var tokens = 0
                            val job = async {
                                generate(engine, "朝の散歩について日本語で二十文、詳しく説明してください。") {
                                    if (++tokens == 4) flowing.complete(Unit)
                                }
                            }
                            flowing.await()
                            assertTrue("The native stream must still be active", job.isActive)
                            val stopAt = SystemClock.elapsedRealtime()
                            job.cancelAndJoin()
                            stops += SystemClock.elapsedRealtime() - stopAt
                        }
                        assertEquals(0, engine.reset())
                        restored += generate(engine, "次の文字列だけをそのまま出力してください。説明や引用符は付けないでください：$target") { }
                        assertEquals(0, engine.reset())
                    }
                }
                val rows = JSONArray()
                for ((index, target) in targets.withIndex()) {
                    val fresh = open().use { engine -> generate(engine,
                        "次の文字列だけをそのまま出力してください。説明や引用符は付けないでください：$target") { } }
                    assertEquals("A cancelled/reset context must match a fresh fixed-seed context", fresh, restored[index])
                    assertTrue(target in fresh)
                    rows.put(JSONObject().put("target", target).put("response", fresh).put("stop_ms", stops[index]).put("matches_fresh", true))
                }
                instrumentation.sendStatus(0, Bundle().apply { putString("geniex_cancel_reset", rows.toString()) })
            }
        } finally { foreground.close() }
    }
}
