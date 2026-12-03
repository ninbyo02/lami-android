package io.github.ninbyo02.lami.ui.screens.home

import com.google.ai.edge.litertlm.Content
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RemoteControlNpuPlannerTest {
    @Test fun finalSdkTextPreservesJsonEscapesWhitespaceAndRepeatedContentExactly() {
        val fragments = listOf("```json\n{\"question\":\"", "同じ", "同じ", "\\n次の行", "\"}\n```")
        val output = extractRemoteControlPlannerText(fragments.map { Content.Text(it) })
        assertEquals("```json\n{\"question\":\"同じ同じ\\n次の行\"}\n```", output)
        assertFalse(output.contains("同じ\n同じ"))
        assertFalse(output.contains("同じ同じ\n次の行"))
    }

    @Test fun heldConversationReturnsExactFinalTextAndClosesBeforeReturning() = runBlocking {
        var closes = 0
        var receivedPrompt: String? = null
        val output = generateRemoteControlHeldPlan("CPU", "planner prompt") {
            object : RemoteControlHeldPlanConversation {
                override fun generate(prompt: String): List<Content> {
                    receivedPrompt = prompt
                    return listOf(Content.Text("{\"question\":\""), Content.Text("同じ"), Content.Text("同じ\\n\"}"))
                }
                override fun close() { closes++ }
            }
        }
        assertEquals("planner prompt", receivedPrompt)
        assertEquals("{\"question\":\"同じ同じ\\n\"}", output)
        assertEquals(1, closes)
    }

    @Test fun heldConversationClosesOnFailureAndCancellationAndDoesNotCreateOnOversizedInput() = runBlocking {
        var closes = 0
        val cancelled = CancellationException("cancelled")
        try {
            generateRemoteControlHeldPlan("GPU", "prompt") {
                object : RemoteControlHeldPlanConversation {
                    override fun generate(prompt: String): List<Content> = throw cancelled
                    override fun close() { closes++; throw IllegalStateException("private cleanup detail") }
                }
            }
            fail("Cancellation must propagate")
        } catch (actual: CancellationException) { assertSame(cancelled, actual) }
        assertEquals(1, closes)
        val blank = expectPlannerFailure {
            generateRemoteControlHeldPlan("GPU", "prompt") {
                object : RemoteControlHeldPlanConversation {
                    override fun generate(prompt: String) = listOf(Content.Text(" "))
                    override fun close() { closes++ }
                }
            }
        }
        assertEquals(RemoteControlPlannerFailureCategory.INVALID_RESPONSE, blank.category)
        assertEquals(2, closes)
        var created = 0
        val oversized = expectPlannerFailure {
            generateRemoteControlHeldPlan("CPU", "x".repeat(RemoteControlPlannerPolicy.MAX_PROMPT_CHARS + 1)) {
                created++
                error("Must not create a conversation")
            }
        }
        assertEquals(RemoteControlPlannerFailureCategory.CONTEXT_LIMIT, oversized.category)
        assertEquals(0, created)
    }

    @Test fun legacyHeldEngineIsRejectedWithoutRunningTheOrdinaryStreamingFallback() = runBlocking {
        var engineClosed = false
        val held = HeldLocalEngine(
            engineKey = HeldEngineKey("/private/model", "CPU", "/private/cache"),
            modelPath = "/private/model", engineInstance = Any(), namespace = "legacy",
            createdAtElapsedMs = 0, lastUsedAtElapsedMs = 0, useCount = 0,
            preferredBackendDryRunSetting = PreferredBackendDryRunSetting.CPU,
            closeEngine = { engineClosed = true },
        )
        val failure = expectPlannerFailure { generateRemoteControlHeldPlan(held, "prompt") }
        assertEquals(RemoteControlPlannerFailureCategory.UNSUPPORTED_CONFIG, failure.category)
        assertEquals("planner_engine_unsupported", failure.safeReasonCode)
        assertFalse(engineClosed) // Engine lifetime remains with the existing utterance owner.
        assertFalse(failure.message.orEmpty().contains("/private"))
    }

    @Test fun requestedOutputBudgetIsAcceptedByTheRealRouteSelectionContract() {
        val requested = RemoteControlPlannerPolicy.NPU_REQUESTED_MAX_OUTPUT_TOKENS
        assertEquals(512, requested)
        assertEquals(requested, NpuStandardRoutePreferences.sanitizeMaxOutputTokens(requested))
        assertTrue(NpuStandardRouteS1Selection(enabled = true, requestedMaxOutputTokens = requested).selectable)
        // The original bug generated successfully, then discarded every result at this contract.
        assertEquals(128, NpuStandardRoutePreferences.sanitizeMaxOutputTokens(384))
        assertFalse(NpuStandardRouteS1Selection(enabled = true, requestedMaxOutputTokens = 384).selectable)
        assertTrue(success("{\"tool\":\"list_devices\",\"arguments\":{}}").succeeded)
        assertFalse(success("{}", requested = 384).succeeded)
    }

    @Test fun sharedHelperUsesFreshConversationsAndReturnsTheOriginalPlannerResponse() = runBlocking {
        val requests = mutableListOf<RemoteControlNpuPlanRequest>()
        val raw = "```json\n{\"tool\":\"list_devices\",\"arguments\":{}}\n```"
        repeat(2) {
            val response = generateRemoteControlNpuPlan("/test/model.litertlm", "planner prompt") { request ->
                requests += request
                success(raw)
            }
            assertEquals(raw, response)
        }
        assertEquals(2, requests.size)
        assertTrue(requests.all { it.chatId < 0 && it.initialTurns.isEmpty() })
        assertNotEquals(requests[0].chatId, requests[1].chatId)
        assertTrue(requests.all { it.requestedMaxOutputTokens == 512 && it.prompt == "planner prompt" })
    }

    @Test fun failedAttemptsHaveUsefulSafeCategoriesWithoutNativePathsOrOutput() = runBlocking {
        val cases = listOf(
            "kotlin_conversation_product_route_disabled" to RemoteControlPlannerFailureCategory.BACKEND_UNAVAILABLE,
            "npu_model_unavailable" to RemoteControlPlannerFailureCategory.BACKEND_UNAVAILABLE,
            "blank_output" to RemoteControlPlannerFailureCategory.INVALID_RESPONSE,
            "kotlin_conversation_blank_output" to RemoteControlPlannerFailureCategory.INVALID_RESPONSE,
            "kotlin_conversation_quality_gate_failed:secret native detail" to RemoteControlPlannerFailureCategory.INVALID_RESPONSE,
            "kotlin_conversation_failure:context length exceeded at /private/model.litertlm" to RemoteControlPlannerFailureCategory.CONTEXT_LIMIT,
            "kotlin_conversation_failure:timed out at /private/model.litertlm" to RemoteControlPlannerFailureCategory.TIMEOUT,
            "kotlin_conversation_failure:unsupported backend /private/model.litertlm" to RemoteControlPlannerFailureCategory.UNSUPPORTED_CONFIG,
            "kotlin_conversation_failure:private text /private/model.litertlm" to RemoteControlPlannerFailureCategory.INFERENCE_FAILURE,
        )
        cases.forEach { (reason, category) ->
            val traces = mutableListOf<String>()
            val failure = expectPlannerFailure {
                generateRemoteControlNpuPlan("/private/model.litertlm", "planner prompt", { traces += it }) {
                    NpuKotlinConversationProductAttempt(failureReason = reason)
                }
            }
            assertEquals(reason, category, failure.category)
            assertEquals("NPU", failure.backend)
            assertTrue(failure.safeReasonCode.matches(Regex("[a-z][a-z0-9_]{0,79}")))
            assertFalse(failure.message.orEmpty().contains("/private"))
            assertTrue(traces.none { "/private" in it || "secret" in it || "private text" in it })
        }
    }

    @Test fun timeoutCrashAndCancellationNeverReturnAnApparentlySuccessfulResponse() = runBlocking {
        val timedOut = expectPlannerFailure {
            generateRemoteControlNpuPlan("/test/model.litertlm", "prompt") {
                success("{}", timeout = true)
            }
        }
        assertEquals(RemoteControlPlannerFailureCategory.TIMEOUT, timedOut.category)
        val crashed = expectPlannerFailure {
            generateRemoteControlNpuPlan("/test/model.litertlm", "prompt") {
                success("{}", freshCrash = true)
            }
        }
        assertEquals(RemoteControlPlannerFailureCategory.INFERENCE_FAILURE, crashed.category)
        val cancellation = CancellationException("cancelled")
        try {
            generateRemoteControlNpuPlan("/test/model.litertlm", "prompt") { throw cancellation }
            fail("Cancellation must propagate")
        } catch (actual: CancellationException) {
            assertSame(cancellation, actual)
        }
    }

    @Test fun unavailableModelAndOversizedInputDoNotStartInference() = runBlocking {
        var calls = 0
        val run: suspend (RemoteControlNpuPlanRequest) -> NpuKotlinConversationProductAttempt = {
            calls++
            success("{}")
        }
        assertEquals(RemoteControlPlannerFailureCategory.BACKEND_UNAVAILABLE,
            expectPlannerFailure { generateRemoteControlNpuPlan(null, "prompt", runAttempt = run) }.category)
        assertEquals(RemoteControlPlannerFailureCategory.INVALID_RESPONSE,
            expectPlannerFailure { generateRemoteControlNpuPlan("/test/model", " ", runAttempt = run) }.category)
        assertEquals(RemoteControlPlannerFailureCategory.CONTEXT_LIMIT,
            expectPlannerFailure {
                generateRemoteControlNpuPlan("/test/model", "x".repeat(RemoteControlPlannerPolicy.MAX_PROMPT_CHARS + 1), runAttempt = run)
            }.category)
        assertEquals(0, calls)
    }

    @Test fun fallbackAndGenericBackendsPreserveTheActionableFailureWithoutExposingDiagnostics() {
        val context = remoteControlPlannerBackendFailure("GPU", IllegalStateException("failed"),
            "context window exceeded in /private/model.litertlm")
        assertEquals(RemoteControlPlannerFailureCategory.CONTEXT_LIMIT, context.category)
        assertEquals("gpu_context_limit", context.safeReasonCode)
        val missing = RemoteControlPlannerException(RemoteControlPlannerFailureCategory.BACKEND_UNAVAILABLE,
            "CPU", "cpu_model_unavailable")
        assertSame(context, preferredRemoteControlPlannerFailure(context, missing))
        assertSame(context, preferredRemoteControlPlannerFailure(missing, context))
        val server = remoteControlPlannerBackendFailure("SERVER", SocketTimeoutException("private server response"))
        assertEquals(RemoteControlPlannerFailureCategory.TIMEOUT, server.category)
        assertEquals("server_timeout", server.safeReasonCode)
        assertFalse(server.message.orEmpty().contains("private"))
        assertSame(server, remoteControlPlannerBackendFailure("SERVER", server))
    }

    private suspend fun expectPlannerFailure(block: suspend () -> Unit): RemoteControlPlannerException {
        try { block() } catch (failure: RemoteControlPlannerException) { return failure }
        error("Expected a typed planner failure")
    }

    private fun success(
        raw: String,
        requested: Int = RemoteControlPlannerPolicy.NPU_REQUESTED_MAX_OUTPUT_TOKENS,
        timeout: Boolean = false,
        freshCrash: Boolean = false,
    ) = NpuKotlinConversationProductAttempt(result = NpuStandardRouteS1Result(
        selection = NpuStandardRouteS1Selection(enabled = true, requestedMaxOutputTokens = requested),
        status = NpuStandardRouteS1Contract.STATUS_SUCCESS,
        reason = NpuStandardRouteS1Contract.REASON_SUCCESS,
        rawOutput = raw,
        sanitizedOutput = raw,
        qualityClassification = NpuStandardRouteS1Contract.QUALITY_NATURAL_JAPANESE,
        runDecodeReached = true,
        npuBackendEvidence = NpuStandardRouteS1Contract.NPU_BACKEND_EVIDENCE,
        fallbackUsed = false,
        timeout = timeout,
        freshCrash = freshCrash,
        promptTemplateOwner = LocalConversationPolicy.PROMPT_TEMPLATE_OWNER,
        promptTemplateEvaluator = LocalConversationPolicy.PROMPT_TEMPLATE_EVALUATOR,
        conversationApiUsed = true,
        appTemplateUsed = false,
        templateOwnershipUnified = true,
        displayText = raw,
    ))
}
