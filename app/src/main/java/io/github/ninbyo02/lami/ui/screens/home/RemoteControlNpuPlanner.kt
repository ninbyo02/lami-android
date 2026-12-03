package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Engine
import java.io.FileNotFoundException
import java.net.SocketTimeoutException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** These are existing route-contract values, not a new native generation-limit implementation. */
internal object RemoteControlPlannerPolicy {
    const val NPU_REQUESTED_MAX_OUTPUT_TOKENS = 512
    const val MAX_PROMPT_CHARS = 12_000
}

internal data class RemoteControlNpuPlanRequest(
    val chatId: Int,
    val modelPath: String,
    val prompt: String,
    val requestedMaxOutputTokens: Int,
    val initialTurns: List<LocalConversationTurn> = emptyList(),
)

/** A final-text boundary; ordinary chat's streaming/Markdown recovery is deliberately not used. */
internal suspend fun generateRemoteControlHeldPlan(held: HeldLocalEngine, prompt: String): String =
    withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val backend = held.preferredBackendDryRunSetting.name
        val engine = held.engineInstance as? Engine ?: throw RemoteControlPlannerException(
            RemoteControlPlannerFailureCategory.UNSUPPORTED_CONFIG, backend, "planner_engine_unsupported",
        )
        generateRemoteControlHeldPlan(backend, prompt) {
            val conversation = engine.createConversation(LocalConversationPolicy.conversationConfig(emptyList()))
            object : RemoteControlHeldPlanConversation {
                override fun generate(prompt: String): List<Content> = conversation.sendMessage(
                    Contents.of(prompt), LocalConversationPolicy.generationExtraContext,
                ).contents.contents
                override fun close() = conversation.close()
            }
        }
    }

/** Injectable final-text SDK boundary for cleanup/cancellation tests without a model or native engine. */
internal interface RemoteControlHeldPlanConversation : AutoCloseable {
    fun generate(prompt: String): List<Content>
}

internal suspend fun generateRemoteControlHeldPlan(
    backend: String,
    prompt: String,
    createConversation: () -> RemoteControlHeldPlanConversation,
): String {
    currentCoroutineContext().ensureActive()
    if (prompt.isBlank()) throw plannerFailure(RemoteControlPlannerFailureCategory.INVALID_RESPONSE, backend, "planner_prompt_empty")
    if (prompt.length > RemoteControlPlannerPolicy.MAX_PROMPT_CHARS) throw plannerFailure(
        RemoteControlPlannerFailureCategory.CONTEXT_LIMIT, backend, "planner_prompt_budget",
    )
    val conversation = try { createConversation() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (error: Exception) { throw remoteControlPlannerBackendFailure(backend, error) }
    var primaryFailure: Throwable? = null
    try {
        currentCoroutineContext().ensureActive()
        val response = extractRemoteControlPlannerText(conversation.generate(prompt))
        currentCoroutineContext().ensureActive()
        return response.takeIf(String::isNotBlank) ?: throw plannerFailure(
            RemoteControlPlannerFailureCategory.INVALID_RESPONSE, backend, "planner_blank_response",
        )
    } catch (error: Throwable) {
        primaryFailure = error
        if (error is Exception) throw remoteControlPlannerBackendFailure(backend, error)
        throw error
    } finally {
        try { conversation.close() }
        catch (error: Throwable) {
            // Cleanup must not turn cancellation into a retryable model failure.
            if (primaryFailure != null) primaryFailure.addSuppressed(error)
            else if (error is Exception) throw remoteControlPlannerBackendFailure(backend, error)
            else throw error
        }
    }
}

/** Preserve literal escapes, whitespace and repeated fragments; never recover or format JSON here. */
internal fun extractRemoteControlPlannerText(contents: List<Content>): String =
    contents.joinToString(separator = "") { content -> if (content is Content.Text) content.text else "" }

/** Shared by the real appliance planner and its explicit, fake-transmit device verification. */
internal suspend fun generateRemoteControlNpuPlan(
    context: Context,
    modelPath: String?,
    prompt: String,
    trace: (String) -> Unit = {},
): String = generateRemoteControlNpuPlan(modelPath, prompt, trace) { request ->
    NpuKotlinConversationProductRoute.run(
        context = context.applicationContext,
        chatId = request.chatId,
        userPrompt = request.prompt,
        initialTurns = request.initialTurns,
        selectedModelFile = request.modelPath,
        requestedMaxOutputTokens = request.requestedMaxOutputTokens,
        // Structured plans require the exact final text. The streaming UI path applies Markdown
        // recovery and may insert line breaks between JSON string/token fragments.
        onPartial = null,
        // Native exception text can contain model paths. Only fixed planner codes leave this helper.
        trace = {},
    )
}

/** Injectable route boundary: JVM tests exercise the same request and result checks without inference. */
internal suspend fun generateRemoteControlNpuPlan(
    modelPath: String?,
    prompt: String,
    trace: (String) -> Unit = {},
    runAttempt: suspend (RemoteControlNpuPlanRequest) -> NpuKotlinConversationProductAttempt,
): String {
    currentCoroutineContext().ensureActive()
    if (modelPath.isNullOrBlank()) throw RemoteControlPlannerException(
        RemoteControlPlannerFailureCategory.BACKEND_UNAVAILABLE, "NPU", "npu_model_unavailable",
    )
    if (prompt.isBlank()) throw RemoteControlPlannerException(
        RemoteControlPlannerFailureCategory.INVALID_RESPONSE, "NPU", "planner_prompt_empty",
    )
    if (prompt.length > RemoteControlPlannerPolicy.MAX_PROMPT_CHARS) throw RemoteControlPlannerException(
        RemoteControlPlannerFailureCategory.CONTEXT_LIMIT, "NPU", "planner_prompt_budget",
    )
    val requestedTokens = RemoteControlPlannerPolicy.NPU_REQUESTED_MAX_OUTPUT_TOKENS
    if (NpuStandardRoutePreferences.sanitizeMaxOutputTokens(requestedTokens) != requestedTokens ||
        !NpuStandardRouteS1Selection(enabled = true, requestedMaxOutputTokens = requestedTokens).selectable
    ) throw RemoteControlPlannerException(
        RemoteControlPlannerFailureCategory.UNSUPPORTED_CONFIG, "NPU", "npu_output_budget_unsupported",
    )
    val request = RemoteControlNpuPlanRequest(
        chatId = RemoteControlChatModelLease.nextConversationId(),
        modelPath = modelPath,
        prompt = prompt,
        requestedMaxOutputTokens = requestedTokens,
    )
    trace("remote_control_planner backend=NPU requested_max_output_tokens=$requestedTokens prompt_chars=${prompt.length}")
    val attempt = try {
        runAttempt(request)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        throw remoteControlPlannerBackendFailure("NPU", error)
    }
    currentCoroutineContext().ensureActive()
    if (!attempt.succeeded) {
        val failure = when {
            attempt.result?.timeout == true -> plannerFailure(RemoteControlPlannerFailureCategory.TIMEOUT, "NPU", "npu_timeout")
            attempt.result?.freshCrash == true -> plannerFailure(RemoteControlPlannerFailureCategory.INFERENCE_FAILURE, "NPU", "npu_runtime_failure")
            attempt.failureReason == "kotlin_conversation_product_route_disabled" -> plannerFailure(RemoteControlPlannerFailureCategory.BACKEND_UNAVAILABLE, "NPU", "npu_route_disabled")
            attempt.failureReason == "npu_model_unavailable" -> plannerFailure(RemoteControlPlannerFailureCategory.BACKEND_UNAVAILABLE, "NPU", "npu_model_unavailable")
            attempt.failureReason in setOf("blank_output", "kotlin_conversation_blank_output") -> plannerFailure(RemoteControlPlannerFailureCategory.INVALID_RESPONSE, "NPU", "npu_blank_response")
            attempt.failureReason.startsWith("kotlin_conversation_quality_gate_failed:") -> plannerFailure(RemoteControlPlannerFailureCategory.INVALID_RESPONSE, "NPU", "npu_output_rejected")
            else -> classifyRemoteControlPlannerFailure("NPU", attempt.failureReason)
        }
        trace("remote_control_planner backend=NPU failure=${failure.safeReasonCode}")
        throw failure
    }
    return attempt.result!!.rawOutput.takeIf(String::isNotBlank) ?: throw plannerFailure(
        RemoteControlPlannerFailureCategory.INVALID_RESPONSE, "NPU", "npu_blank_response",
    )
}

/** The original exception is retained for debugging; only fixed codes are exposed to the sheet. */
internal fun remoteControlPlannerBackendFailure(
    backend: String,
    error: Exception,
    diagnosticText: String? = null,
): RemoteControlPlannerException {
    if (error is CancellationException) throw error
    if (error is RemoteControlPlannerException) return error
    return when (error) {
        is SocketTimeoutException -> plannerFailure(RemoteControlPlannerFailureCategory.TIMEOUT, backend, "${backend.lowercase(Locale.ROOT)}_timeout", error)
        is FileNotFoundException -> plannerFailure(RemoteControlPlannerFailureCategory.BACKEND_UNAVAILABLE, backend, "${backend.lowercase(Locale.ROOT)}_model_unavailable", error)
        else -> classifyRemoteControlPlannerFailure(backend, diagnosticText?.takeIf(String::isNotBlank) ?: error.message.orEmpty(), error)
    }
}

/** Missing fallback models must not overwrite the useful failure from an available backend. */
internal fun preferredRemoteControlPlannerFailure(
    previous: RemoteControlPlannerException?,
    next: RemoteControlPlannerException,
): RemoteControlPlannerException = if (previous == null ||
    (previous.category == RemoteControlPlannerFailureCategory.BACKEND_UNAVAILABLE &&
        next.category != RemoteControlPlannerFailureCategory.BACKEND_UNAVAILABLE)
) next else previous

private fun classifyRemoteControlPlannerFailure(
    backend: String,
    privateDiagnostic: String,
    cause: Exception? = null,
): RemoteControlPlannerException {
    val diagnostic = privateDiagnostic.lowercase(Locale.ROOT)
    val prefix = backend.lowercase(Locale.ROOT)
    return when {
        listOf("context window", "context length", "context limit", "token limit", "max_num_tokens", "input sequence length").any { it in diagnostic } ->
            plannerFailure(RemoteControlPlannerFailureCategory.CONTEXT_LIMIT, backend, "${prefix}_context_limit", cause)
        "timeout" in diagnostic || "timed out" in diagnostic ->
            plannerFailure(RemoteControlPlannerFailureCategory.TIMEOUT, backend, "${prefix}_timeout", cause)
        "unsupported" in diagnostic || "not supported" in diagnostic ->
            plannerFailure(RemoteControlPlannerFailureCategory.UNSUPPORTED_CONFIG, backend, "${prefix}_unsupported_config", cause)
        else -> plannerFailure(RemoteControlPlannerFailureCategory.INFERENCE_FAILURE, backend, "${prefix}_generation_failed", cause)
    }
}

private fun plannerFailure(
    category: RemoteControlPlannerFailureCategory,
    backend: String,
    code: String,
    cause: Exception? = null,
) = RemoteControlPlannerException(category, backend, code, cause)
