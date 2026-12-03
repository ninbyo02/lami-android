package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import io.github.ninbyo02.lami.ui.text.MarkdownStreamingMode
import java.io.File

internal data class LocalImageBenchmarkResult(val response: String)

/** Runs comparison cases through the same media route used by the current chat. */
internal suspend fun runLocalImageConversation(
    context: Context,
    capability: LocalImageInputCapability.Supported,
    prompt: String,
    imageFilePaths: List<String>,
    history: List<LocalConversationTurn>,
    markdownStreamingMode: MarkdownStreamingMode,
    onPartial: (String) -> Unit,
    appendTrace: (String) -> Unit,
): LocalImageBenchmarkResult {
    val plan = capability.backendPlan
    require(plan.languageBackend != LocalImageLanguageBackend.NPU) { "Use the NPU Conversation route" }
    val boundedHistory = LocalConversationHistoryPolicy.bounded(history)
    require(requireLocalImageContextWithinLimit(imageFilePaths, boundedHistory) > 0) { "Image context required" }
    appendTrace("LOCAL_IMAGE ${plan.diagnostics(imageFilePaths.size)}")
    val route = LiteRtLmMediaRoute(
        modelPath = capability.modelPath,
        textBackends = listOf(LiteRtMediaBackend.valueOf(plan.languageBackend.name)),
        mediaBackends = LiteRtMediaBackends(image = LiteRtMediaBackend.valueOf(plan.visionBackend.name), audio = null),
    )
    val response = StringBuilder()
    val streaming = StreamingAppendContext()
    val result = route.generate(context, prompt, boundedHistory, imageFilePaths.map(::File), audioFile = null) { delta ->
        appendMarkdownStreamingChunk(response, delta, streaming, markdownStreamingMode = markdownStreamingMode,
            appendTrace = appendTrace)
        onPartial(response.toString())
    }
    return LocalImageBenchmarkResult(result.first)
}
