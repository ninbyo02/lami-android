package io.github.ninbyo02.lami.geniex

import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmApplyChatTemplateOutput
import com.geniex.sdk.bean.SamplerConfig
import com.geniex.sdk.bean.ToolCall
import io.github.ninbyo02.lami.viewmodels.ToolProbeResult
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject

private const val TOOL_NAME = "lami_check_tool"
private const val CHALLENGE = "challenge"
private const val TOOL_CALL_GRAMMAR_TYPE = 3 // GENIEX_GRAMMAR_TYPE_TOOL_CALLS in GenieX 0.10.0.
private const val MAX_TOKENS = 128

internal suspend fun probeGenieXToolCalling(engine: LlmWrapper): ToolProbeResult {
    val challenge = "check-${Random.nextInt(10000, 100000)}"
    val proof = "PASS-${Random.nextInt(100000, 1000000)}"
    val schema = genieXToolSchema()
    val request = ChatMessage(
        role = "user",
        content = "Call $TOOL_NAME with the challenge string \"$challenge\". " +
            "After the tool returns its result, reply with only that exact result.",
    )
    val initial = engine.applyChatTemplate(arrayOf(request), schema, false, parallelToolCalls = false).getOrThrow()
    val grammar = initial.chatTemplateGrammar
    if (grammar == null || grammar.grammarType != TOOL_CALL_GRAMMAR_TYPE || grammar.grammar.isNullOrBlank()) {
        return ToolProbeResult.NOT_SUPPORTED
    }
    genieXToolCallFailure(engine.generateForToolProbe(initial), challenge)?.let { return it }

    // The Android SDK returns raw tokens. Reinsert only the expected, validated call.
    val call = ToolCall(
        id = "lami-probe-1",
        name = TOOL_NAME,
        arguments = JSONObject().put(CHALLENGE, challenge).toString(),
    )
    val turns = arrayOf(
        request,
        ChatMessage(role = "assistant", content = "", toolCalls = listOf(call)),
        ChatMessage(role = "tool", content = proof, toolCallId = call.id, toolName = TOOL_NAME),
    )
    val continuation = engine.applyChatTemplate(turns, schema, false, parallelToolCalls = false).getOrThrow()
    if (proof !in continuation.formattedText) return ToolProbeResult.RESULT_NOT_USED
    return if (usesGenieXToolResult(engine.generateForToolProbe(continuation), proof)) {
        ToolProbeResult.VERIFIED
    } else {
        ToolProbeResult.RESULT_NOT_USED
    }
}

private suspend fun LlmWrapper.generateForToolProbe(template: LlmApplyChatTemplateOutput): String {
    val output = StringBuilder()
    consumeGenieXStream(
        stream = generateStreamFlow(
            template.formattedText,
            config = GenerationConfig(
                maxTokens = MAX_TOKENS,
                samplerConfig = SamplerConfig(topK = 1, chatTemplateGrammar = template.chatTemplateGrammar),
            ),
        ),
        maxTokens = MAX_TOKENS,
        stopStream = { stopStream().getOrThrow() },
        onToken = { output.append(it) },
    )
    return output.toString()
}

private fun genieXToolSchema(): String =
    JSONArray().put(JSONObject().put("type", "function").put("function", JSONObject()
        .put("name", TOOL_NAME)
        .put("description", "Return a test result for a challenge. This has no side effects.")
        .put("parameters", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put(CHALLENGE, JSONObject().put("type", "string")))
            .put("required", JSONArray().put(CHALLENGE))
            .put("additionalProperties", false)))).toString()

private val gemmaToolCall = Regex(
    """<\|tool_call>\s*call:([\w]+)\s*\{\s*challenge\s*:\s*<\|"\|>([\w-]{1,64})<\|"\|>\s*\}\s*<tool_call\|>""",
)
private val xmlToolCall = Regex("""<tool_call>\s*(\{.*\})\s*</tool_call>""", RegexOption.DOT_MATCHES_ALL)
private val thoughtPrefix = Regex("""^<\|channel>thought\b.*?<channel\|>\s*""", RegexOption.DOT_MATCHES_ALL)
private val turnEnd = Regex("""(?:<turn\|>|<eos>|<\|im_end\|>|<\|tool_response>)$""")

/** A null failure means that exactly the expected native call was found. */
internal fun genieXToolCallFailure(output: String, challenge: String): ToolProbeResult? {
    val call = cleanProbeOutput(output)
    gemmaToolCall.matchEntire(call)?.let { match ->
        val (name, argument) = match.destructured
        return if (name == TOOL_NAME && argument == challenge) null else ToolProbeResult.INVALID_CALL
    }
    xmlToolCall.matchEntire(call)?.let { match ->
        val body = match.groupValues[1]
        if ("<tool_call>" in body || "</tool_call>" in body) return ToolProbeResult.INVALID_CALL
        val json = runCatching { JSONObject(body) }.getOrNull()
        val args = json?.optJSONObject("arguments")
        return if (json?.length() == 2 && json.opt("name") == TOOL_NAME &&
            args?.length() == 1 && args.opt(CHALLENGE) == challenge
        ) null else ToolProbeResult.INVALID_CALL
    }
    return if ("<|tool_call>" in call || "<tool_call>" in call || "<tool_call|>" in call || "</tool_call>" in call) {
        ToolProbeResult.INVALID_CALL
    } else {
        ToolProbeResult.NO_CALL
    }
}

internal fun usesGenieXToolResult(output: String, proof: String): Boolean {
    val result = cleanProbeOutput(output).trimEnd('.', '!', '。', '！').trim()
    return result == proof || result == "\"$proof\"" || result == "'$proof'"
}

private fun cleanProbeOutput(output: String): String =
    output.trim().replaceFirst(thoughtPrefix, "").replace(turnEnd, "").trim()
