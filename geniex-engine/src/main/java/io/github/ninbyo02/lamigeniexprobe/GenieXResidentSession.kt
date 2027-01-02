package io.github.ninbyo02.lamigeniexprobe

import android.content.Context
import android.os.SystemClock
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.SamplerConfig
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Reuses weights across turns and resets KV state before sending a full chat history.
 */
internal class GenieXResidentSession(
    private val openEngine: suspend (File, ComputeTarget) -> Engine,
    private val findModel: suspend (() -> Unit) -> Lfm3ModelPolicy.VerifiedModel?,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) {
    constructor(context: Context) : this(
        openEngine = { model, compute -> SdkEngine.open(context, model, compute) },
        findModel = { checkStopped -> Lfm3ModelPolicy.reference.findModel(context, checkStopped) },
    )

    internal class MissingModelException : Exception()

    internal interface Engine : AutoCloseable {
        suspend fun reset()
        suspend fun stream(turns: List<Turn>, maxTokens: Int): Flow<LlmStreamResult>
        suspend fun stopStream(): Result<Unit>
    }

    private val mutex = Mutex()
    private var loaded: LoadedEngine? = null

    internal data class Turn(val role: String, val text: String) {
        init {
            require(role in listOf("system", "user", "assistant")) { "Invalid chat role" }
            require(text.isNotBlank() && text.length <= 10000) { "Invalid chat text" }
        }
    }

    internal data class Outcome(
        val text: String,
        val compute: ComputeTarget,
        val modelReused: Boolean,
        val loadMs: Long,
        val generationMs: Long,
        val ttftMs: Double?,
        val callbackFirstMs: Long?,
        val generatedTokens: Long?,
        val decodeTps: Double?,
        val promptTokens: Long?,
        val chunkCount: Int,
        val stopReason: String?,
    ) {
        fun toMetricsJson() = JSONObject().apply {
            put("requested_compute", compute.value)
            put("model_reused", modelReused)
            put("model_load_ms", loadMs)
            put("generation_ms", generationMs)
            put("ttft_ms", ttftMs)
            put("callback_first_ms", callbackFirstMs)
            put("generated_tokens", generatedTokens)
            put("decode_tok_s", decodeTps)
            put("prompt_tokens", promptTokens)
            put("chunk_count", chunkCount)
            put("stop_reason", stopReason)
            put("output_chars", text.length)
            put("npu_hardware_offload_verified", false)
        }
    }

    private data class EngineKey(
        val file: File,
        val version: Lfm3ModelPolicy.FileVersion,
        val compute: ComputeTarget,
    )

    private data class LoadedEngine(val key: EngineKey, val engine: Engine)

    suspend fun generate(
        compute: ComputeTarget,
        turns: List<Turn>,
        maxTokens: Int,
        stop: Deferred<Unit>,
        onChunk: (String) -> Unit,
    ): Outcome = mutex.withLock {
        withContext(dispatcher) {
            fun checkStopped() {
                ensureActive()
                if (stop.isCompleted) throw CancellationException("GenieX request stopped")
            }

            checkStopped()
            val started = nowMs()
            val model = findModel(::checkStopped)
            checkStopped()
            if (model == null) throw MissingModelException()
            val key = EngineKey(model.file, model.version, compute)
            val reused = loaded?.key == key
            val loadMs = if (reused) 0L else {
                releaseEngine()
                // Keep ownership of the handle even if cancellation races native creation.
                withContext(NonCancellable) {
                    if (!model.isCurrent()) throw MissingModelException()
                    loaded = LoadedEngine(key, openEngine(model.file, compute))
                }
                nowMs() - started
            }
            val engine = checkNotNull(loaded).engine
            var streamCompleted = false
            try {
                checkStopped()
                // The SDK opens by path. Discard the session if that file changed during creation.
                if (!model.isCurrent()) throw MissingModelException()
                if (reused) engine.reset()
                val stream = engine.stream(turns, maxTokens)
                checkStopped()
                val start = nowMs()
                val text = StringBuilder()
                var first: Long? = null
                var chunkCount = 0
                val profile = consumeGenieXStream(stream, maxTokens, stop, engine::stopStream) { token ->
                    if (first == null) first = nowMs() - start
                    text.append(token)
                    chunkCount++
                    onChunk(token)
                }
                streamCompleted = true
                checkStopped()
                Outcome(
                    text = text.toString(),
                    compute = compute,
                    modelReused = reused,
                    loadMs = loadMs,
                    generationMs = nowMs() - start,
                    ttftMs = profile?.ttftMs,
                    callbackFirstMs = first,
                    generatedTokens = profile?.generatedTokens,
                    decodeTps = profile?.decodingSpeed,
                    promptTokens = profile?.promptTokens,
                    chunkCount = chunkCount,
                    stopReason = profile?.stopReason,
                )
            } catch (failure: Throwable) {
                if (failure !is CancellationException || !streamCompleted) {
                    try {
                        releaseEngine()
                    } catch (closeFailure: Throwable) {
                        if (closeFailure === failure) throw failure
                        if (failure is CancellationException) {
                            throw CancellationException("GenieX cancelled and session cleanup failed", failure).apply {
                                addSuppressed(closeFailure)
                            }
                        }
                        failure.addSuppressed(closeFailure)
                    }
                }
                throw failure
            }
        }
    }

    private fun releaseEngine() {
        val engine = loaded?.engine ?: return
        loaded = null
        engine.close()
    }

    suspend fun close() = mutex.withLock {
        withContext(dispatcher) { releaseEngine() }
    }

    private class SdkEngine(private val wrapper: LlmWrapper) : Engine {
        override suspend fun reset() {
            val status = wrapper.reset()
            check(status == 0) { "GenieX session reset failed: $status" }
        }

        override suspend fun stream(turns: List<Turn>, maxTokens: Int): Flow<LlmStreamResult> {
            val template = wrapper.applyChatTemplate(
                turns.map { ChatMessage(role = it.role, content = it.text) }.toTypedArray(),
                tools = null,
                enableThinking = false,
            ).getOrThrow()
            val generation = GenerationConfig(
                maxTokens = maxTokens,
                samplerConfig = SamplerConfig(
                    temperature = 0.1f,
                    topK = 50,
                    repetitionPenalty = 1.1f,
                    chatTemplateGrammar = template.chatTemplateGrammar,
                ),
            )
            return wrapper.generateStreamFlow(template.formattedText, config = generation)
        }

        override suspend fun stopStream(): Result<Unit> = wrapper.stopStream()

        override fun close() {
            val status = wrapper.destroy()
            check(status == 0) { "GenieX session destruction failed: $status" }
        }

        companion object {
            suspend fun open(context: Context, model: File, compute: ComputeTarget): SdkEngine {
                val error = AtomicReference<String?>(null)
                GenieXSdk.getInstance().init(context.applicationContext, object : GenieXSdk.InitCallback {
                    override fun onSuccess() = Unit
                    override fun onFailure(reason: String) { error.set(reason) }
                })
                check(error.get() == null) { "GenieX init failure: " + error.get() }
                val wrapper = LlmWrapper.builder().llmCreateInput(
                    LlmCreateInput(
                        model_path = model.path,
                        config = ModelConfig(
                            nCtx = 4096,
                            nThreads = 4,
                            nThreadsBatch = 4,
                            nBatch = 512,
                            nUBatch = 256,
                        ),
                        runtime_id = "llama_cpp",
                        compute_unit = compute.value,
                    ),
                ).build().getOrThrow()
                return SdkEngine(wrapper)
            }
        }
    }
}
