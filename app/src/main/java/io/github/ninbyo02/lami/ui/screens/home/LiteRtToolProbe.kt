package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.ToolCall
import com.google.ai.edge.litertlm.tool
import io.github.ninbyo02.lami.viewmodels.ToolProbeResult
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val LITERT_TOOL_PROBE_TIMEOUT_MS = 120_000L
private const val LITERT_TOOL_PROBE_NAME = "lami_probe_lookup"

private object LiteRtToolProbeTool : OpenApiTool {
    override fun getToolDescriptionJsonString(): String = """
        {
          "name": "$LITERT_TOOL_PROBE_NAME",
          "description": "Returns the verification code for a reference.",
          "parameters": {
            "type": "object",
            "properties": {"reference": {"type": "string", "description": "The reference to look up."}},
            "required": ["reference"]
          }
        }
    """.trimIndent()

    override fun execute(paramsJsonString: String): String = error("The probe handles the synthetic result manually")
}

internal suspend fun probeLiteRtToolCalling(
    context: Context,
    modelPath: String,
    backend: LiteRtMediaBackend,
): ToolProbeResult = withTimeoutOrNull(LITERT_TOOL_PROBE_TIMEOUT_MS) {
    withContext(Dispatchers.IO) {
        try {
            if (!File(modelPath).isFile) return@withContext ToolProbeResult.ERROR
            val verifiedNpuPackage = backend == LiteRtMediaBackend.NPU && NpuImageInputPolicy.isSm8750Package(modelPath)
            val cacheDir = context.cacheDir.resolve(
                if (verifiedNpuPackage) "litertlm_npu_product_candidate" else "litertlm_tool_probe",
            ).apply { mkdirs() }
            Engine(
                EngineConfig(
                    modelPath = modelPath,
                    backend = backend.engineBackend(context.applicationInfo.nativeLibraryDir),
                    maxNumTokens = NPU_S1_PERSISTENT_ENGINE_OFFICIAL_TOTAL_TOKEN_LIMIT.takeIf { verifiedNpuPackage },
                    cacheDir = cacheDir.absolutePath,
                ),
            ).use { engine ->
                engine.initialize()
                currentCoroutineContext().ensureActive()
                engine.createConversation(
                    LocalConversationPolicy.conversationConfig().copy(
                        tools = listOf(tool(LiteRtToolProbeTool)),
                        automaticToolCalling = false,
                    ),
                ).use { conversation ->
                    runLiteRtToolProbe(conversation)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ToolProbeResult.ERROR
        } catch (_: LinkageError) {
            ToolProbeResult.ERROR
        }
    }
} ?: ToolProbeResult.TIMEOUT

private suspend fun runLiteRtToolProbe(conversation: Conversation): ToolProbeResult {
    try {
        val reference = "ref-${UUID.randomUUID().toString().take(8)}"
        val prompt = "Call $LITERT_TOOL_PROBE_NAME exactly once with reference '$reference'. " +
            "After receiving the tool response, reply with its code verbatim."
        val initial = conversation.readToolProbeTurn(Message.user(prompt))
        if (initial.calls.isEmpty()) return ToolProbeResult.NO_CALL
        val call = initial.calls.singleOrNull()
        if (call?.name != LITERT_TOOL_PROBE_NAME || call.arguments != mapOf("reference" to reference)) {
            return ToolProbeResult.INVALID_CALL
        }

        val marker = "result-${UUID.randomUUID().toString().take(8)}"
        val toolResponse = Content.ToolResponse(LITERT_TOOL_PROBE_NAME, mapOf("code" to marker))
        val final = conversation.readToolProbeTurn(Message.tool(Contents.of(toolResponse)))
        if (final.calls.isNotEmpty()) return ToolProbeResult.INVALID_CALL
        val code = Regex("(?<![A-Za-z0-9_-])${Regex.escape(marker)}(?![A-Za-z0-9_-])")
        return if (code.containsMatchIn(final.text)) ToolProbeResult.VERIFIED else ToolProbeResult.RESULT_NOT_USED
    } catch (cancelled: CancellationException) {
        runCatching { conversation.cancelProcess() }
        throw cancelled
    }
}

private data class LiteRtToolProbeTurn(val calls: List<ToolCall>, val text: String)

private suspend fun Conversation.readToolProbeTurn(message: Message): LiteRtToolProbeTurn {
    val calls = mutableListOf<ToolCall>()
    val text = StringBuilder()
    sendMessageAsync(message, LocalConversationPolicy.generationExtraContext).collect { part ->
        currentCoroutineContext().ensureActive()
        calls += part.toolCalls
        part.contents.contents.filterIsInstance<Content.Text>().forEach { text.append(it.text) }
    }
    return LiteRtToolProbeTurn(calls, text.toString())
}
