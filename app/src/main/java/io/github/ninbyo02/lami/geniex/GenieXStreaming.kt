package io.github.ninbyo02.lami.geniex

import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ProfilingData
import java.io.IOException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withContext

// Re-tokenizing the combined prompt can change token boundaries. Leave room for
// that and the model's end token when budgeting the continuation.
private const val GENIEX_CONTINUATION_CONTEXT_RESERVE = 32

internal class GenieXOutputLimitExceeded : IOException("GenieX の応答が長さの上限を超えました")

/** Shared by the service and receiver. The final reply repeats the streamed text. */
internal class GenieXOutputBudget {
    private var chunks = 0
    private var characters = 0

    fun recordChunk(text: String) {
        if (chunks >= MAX_CHUNKS || text.length > MAX_CHUNK_CHARS || text.length > MAX_OUTPUT_CHARS - characters) {
            throw GenieXOutputLimitExceeded()
        }
        chunks++
        characters += text.length
    }

    companion object {
        // Room for every token in the context, including a continued reply.
        const val MAX_CHUNKS = GENIEX_CONTEXT_TOKENS
        const val MAX_CHUNK_CHARS = 4_096
        const val MAX_OUTPUT_CHARS = 64 * 1024

        fun checkFinal(text: String) {
            if (text.length > MAX_OUTPUT_CHARS) throw GenieXOutputLimitExceeded()
        }
    }
}

internal suspend fun generateGenieXText(
    prompt: String,
    maxTokens: Int,
    output: StringBuilder,
    generate: suspend (prompt: String, maxTokens: Int) -> GenieXCompletion,
    continueGeneration: suspend (prompt: String, maxTokens: Int) -> GenieXCompletion?,
): GenieXCompletion {
    val first = generate(prompt, maxTokens)
    val inputTokens = first.inputTokens ?: return first
    val outputTokens = first.outputTokens ?: return first
    if (maxTokens != GENIEX_CHAT_MAX_OUTPUT_TOKENS || first.finishReason != "length" ||
        outputTokens < maxTokens || output.isBlank()
    ) return first

    val contextBudget = GENIEX_CONTEXT_TOKENS - GENIEX_CONTINUATION_CONTEXT_RESERVE
    if (inputTokens >= contextBudget || outputTokens >= contextBudget - inputTokens) return first
    val remaining = (contextBudget - inputTokens - outputTokens).toInt()

    currentCoroutineContext().ensureActive()
    val firstLength = output.length
    // The chat template already opens the assistant turn. Include its exact
    // streamed prefix so the model can keep writing inside the same code block.
    val second = continueGeneration(prompt + output, remaining)
    if (second == null) {
        return if (output.length == firstLength) first
        else first.copy(outputTokens = null, decodeDurationNs = null)
    }
    val finishReason = when (second.finishReason) {
        "length" -> "context_length"
        null -> first.finishReason
        else -> second.finishReason
    }
    return first.copy(
        finishReason = finishReason,
        outputTokens = second.outputTokens?.let { outputTokens + it },
        decodeDurationNs = first.decodeDurationNs?.let { firstDuration ->
            second.decodeDurationNs?.let { firstDuration + it }
        },
    )
}

internal suspend fun consumeGenieXStream(
    stream: Flow<LlmStreamResult>,
    maxTokens: Int,
    stopStream: suspend () -> Unit,
    onToken: suspend (String) -> Unit,
): ProfilingData? = coroutineScope {
    // GenieX 0.10.0 uses trySend for tokens and completion. Reserve space for
    // the entire bounded generation even when the UI or Binder consumer stalls.
    val events = stream.buffer(maxTokens + 2).produceIn(this)
    var completion: LlmStreamResult.Completed? = null
    try {
        for (event in events) {
            when (event) {
                is LlmStreamResult.Token -> onToken(event.text)
                is LlmStreamResult.Completed -> completion = event
                is LlmStreamResult.Error -> throw IllegalStateException(
                    "GenieX streaming failed", event.throwable
                )
            }
        }
    } catch (failure: Throwable) {
        if (completion == null) {
            // The producer can still be inside a blocking JNI call. Request
            // stop before leaving the scope, which joins the producer.
            withContext(NonCancellable) {
                try {
                    stopStream()
                } catch (stopFailure: Throwable) {
                    if (stopFailure !== failure) failure.addSuppressed(stopFailure)
                }
            }
        }
        throw failure
    } finally {
        events.cancel()
    }
    checkNotNull(completion) { "GenieX stream ended without a completion event" }.profile
}
