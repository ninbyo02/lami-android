package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.api.OllamaChatMessage
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.entity.isCalendarReadHistory
import io.github.ninbyo02.lami.db.entity.isIntentMemoryReviewHistory
import org.json.JSONObject
import org.json.JSONArray
import kotlin.math.min

internal const val REMOTE_CHAT_HISTORY_MESSAGE_LIMIT = 24

private const val REMOTE_CHAT_FALLBACK_CONTEXT_WINDOW = 8_192

internal const val REMOTE_CHAT_DEFAULT_MAX_OUTPUT_TOKENS = 8_192

private const val REMOTE_CHAT_MESSAGE_OVERHEAD_TOKENS = 4

private const val REMOTE_CHAT_REQUEST_OVERHEAD_TOKENS = 16

private const val REMOTE_CHAT_CONTEXT_SAFETY_TOKENS = 64

private const val REMOTE_CHAT_MIN_OUTPUT_TOKENS = 512

private const val REMOTE_CHAT_IMAGE_RESERVE_TOKENS = 1_024

private fun remoteContextWindowOrDefault(contextWindow: Int?): Int =
    contextWindow?.takeIf { it > 0 } ?: REMOTE_CHAT_FALLBACK_CONTEXT_WINDOW

// Keep enough bytes for a longer message to exceed the context budget and break the retained suffix.
internal fun remoteChatHistoryByteLimit(contextWindow: Int?): Long =
    remoteContextWindowOrDefault(contextWindow).toLong() * 2 + 1

internal data class RemoteChatTokenBudget(
    val contextWindow: Int,
    val requestedOutputTokens: Int,
    val effectiveOutputTokens: Int,
    val inputTokenBudget: Int,
    val estimatedCurrentInputTokens: Int,
)

// Ollama and OpenAI-compatible servers do not expose one shared tokenizer API.
// UTF-8 bytes / 2 deliberately overestimates typical English and Japanese prompts.
internal fun estimateRemoteChatContentTokens(content: String): Int =
    ((content.toByteArray(Charsets.UTF_8).size + 1) / 2).coerceAtLeast(1)

private fun estimateRemoteChatMessageTokens(message: OllamaChatMessage): Int {
    val imageReserve = (message.images?.size ?: 0).toLong() * REMOTE_CHAT_IMAGE_RESERVE_TOKENS
    val estimatedTokens = REMOTE_CHAT_MESSAGE_OVERHEAD_TOKENS.toLong() +
        estimateRemoteChatContentTokens(message.content) +
        imageReserve
    return estimatedTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

private fun eligibleRemoteChatHistory(
    history: List<Message>,
    historyLimit: Int,
): List<OllamaChatMessage> = history.asSequence()
    .filter { message ->
        !message.isCalendarReadHistory() && !message.isIntentMemoryReviewHistory() && message.message.isNotBlank() &&
            (message.isSendbyMe || message.status == MessageStatus.COMPLETED)
    }
    .map { message ->
        OllamaChatMessage(
            role = if (message.isSendbyMe) "user" else "assistant",
            content = message.message,
        )
    }
    .toList()
    .takeLast(historyLimit.coerceAtLeast(0))

internal fun resolveRemoteChatTokenBudget(
    contextWindow: Int?,
    currentContent: String,
    currentImageCount: Int = 0,
    requestedOutputTokens: Int = REMOTE_CHAT_DEFAULT_MAX_OUTPUT_TOKENS,
    history: List<Message> = emptyList(),
    historyLimit: Int = REMOTE_CHAT_HISTORY_MESSAGE_LIMIT,
): RemoteChatTokenBudget {
    require(currentContent.isNotBlank()) { "Current remote chat message must not be blank" }
    val effectiveContextWindow = remoteContextWindowOrDefault(contextWindow)
    val requested = requestedOutputTokens.coerceAtLeast(1)
    val currentMessage = OllamaChatMessage(
        role = "user",
        content = currentContent,
        images = List(currentImageCount.coerceAtLeast(0)) { "reserved-image" }.ifEmpty { null },
    )
    val estimatedCurrentInput = REMOTE_CHAT_REQUEST_OVERHEAD_TOKENS +
        estimateRemoteChatMessageTokens(currentMessage)
    val availableForOutput = effectiveContextWindow.toLong() -
        estimatedCurrentInput - REMOTE_CHAT_CONTEXT_SAFETY_TOKENS
    require(availableForOutput >= 1L) {
        "Current remote chat input exceeds the available context window"
    }
    val minimumOutput = min(
        requested.toLong(),
        min(REMOTE_CHAT_MIN_OUTPUT_TOKENS.toLong(), availableForOutput),
    )
    val desiredHistoryTokens = eligibleRemoteChatHistory(history, historyLimit)
        .sumOf { estimateRemoteChatMessageTokens(it).toLong() }
    val reservedHistoryTokens = min(
        desiredHistoryTokens,
        (availableForOutput - minimumOutput).coerceAtLeast(0L),
    )
    val effectiveOutput = min(
        requested.toLong(),
        availableForOutput - reservedHistoryTokens,
    ).coerceAtLeast(1L).toInt()
    val inputBudget = effectiveContextWindow - effectiveOutput - REMOTE_CHAT_CONTEXT_SAFETY_TOKENS
    return RemoteChatTokenBudget(
        contextWindow = effectiveContextWindow,
        requestedOutputTokens = requested,
        effectiveOutputTokens = effectiveOutput,
        inputTokenBudget = inputBudget,
        estimatedCurrentInputTokens = estimatedCurrentInput,
    )
}

internal fun buildRemoteChatMessages(
    history: List<Message>,
    currentContent: String,
    currentImages: List<String> = emptyList(),
    inputTokenBudget: Int,
    historyLimit: Int = REMOTE_CHAT_HISTORY_MESSAGE_LIMIT,
): List<OllamaChatMessage> {
    require(currentContent.isNotBlank()) { "Current remote chat message must not be blank" }
    val eligibleHistory = eligibleRemoteChatHistory(history, historyLimit)

    val currentMessage = OllamaChatMessage(
        role = "user",
        content = currentContent,
        images = currentImages.ifEmpty { null },
    )
    val inputBudget = inputTokenBudget.coerceAtLeast(1)
    var estimatedTokens =
        REMOTE_CHAT_REQUEST_OVERHEAD_TOKENS + estimateRemoteChatMessageTokens(currentMessage)
    var retainedHistoryStart = eligibleHistory.size

    for (index in eligibleHistory.indices.reversed()) {
        val nextEstimate = estimateRemoteChatMessageTokens(eligibleHistory[index])
        if (estimatedTokens.toLong() + nextEstimate > inputBudget) {
            break
        }
        estimatedTokens += nextEstimate
        if (eligibleHistory[index].role == "user") {
            retainedHistoryStart = index
        }
    }

    val retainedHistory = eligibleHistory.subList(retainedHistoryStart, eligibleHistory.size)
    return retainedHistory + currentMessage
}

internal fun buildOpenAiCompatibleChatRequestJson(
    model: String,
    messages: List<OllamaChatMessage>,
    maxOutputTokens: Int,
): String = JSONObject()
    .put("model", model)
    .put(
        "messages",
        JSONArray().apply {
            messages.forEach { message ->
                put(
                    JSONObject()
                        .put("role", message.role)
                        .put("content", message.content),
                )
            }
        },
    )
    .put("max_tokens", maxOutputTokens.coerceAtLeast(1))
    .put("stream", true)
    .toString()

internal fun parseOllamaChatAssistantContent(json: JSONObject): String? =
    json.optJSONObject("message")
        ?.optString("content")
        ?.takeIf { it.isNotEmpty() }

internal fun parseOllamaChatThinkingContent(json: JSONObject): String? =
    json.optJSONObject("message")
        ?.optString("thinking")
        ?.takeIf { it.isNotEmpty() }

internal fun describeThinkingOnlyCompletion(
    thinkingCharacterCount: Int,
    doneReason: String?,
    outputTokens: Int?,
    effectiveOutputTokens: Int,
): String {
    if (thinkingCharacterCount <= 0) return "Empty response"
    val exhaustedBudget =
        doneReason.equals("length", ignoreCase = true) ||
            (outputTokens != null && outputTokens >= effectiveOutputTokens)
    return if (exhaustedBudget) {
        "Thinking exhausted the output token budget before assistant content was produced " +
            "(${outputTokens ?: effectiveOutputTokens} tokens)"
    } else {
        "Thinking completed without assistant content" +
            doneReason?.let { " (reason=$it)" }.orEmpty()
    }
}
