package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.RetrievedReplyContext
import io.github.ninbyo02.lami.skills.web.WebSearchContext

/** Retrieval is completed before web answer streaming. Forecasts retain their existing full-reply validation. */
internal class LocalReplyContext private constructor(
    private val weather: LocalWeatherContext?,
    val webSearch: WebSearchContext?,
) : RetrievedReplyContext {
    override val requiresFinalValidation: Boolean get() = weather != null || webSearch?.requiresFinalValidation == true
    override val modelInstructions: String? get() = webSearch?.modelInstructions
    override val allowsModelTools: Boolean get() = webSearch?.allowsModelTools ?: true

    override suspend fun withUserPrompt(prompt: String): String {
        val evidence = listOfNotNull(weather?.note(), webSearch?.evidenceBlock()).joinToString("\n\n")
        return "$evidence\n\nユーザーの質問：\n$prompt"
    }
    override fun finalReply(reply: String): String {
        val grounded = weather?.finalReply(reply) ?: reply
        return webSearch?.finalReply(grounded) ?: grounded
    }
    fun partialReply(reply: String): String = if (requiresFinalValidation) "" else reply
    fun knownFailureReply(): String? = weather?.knownFailureReply()
    fun turnMemory(): LocalWeatherTurnMemory? = weather?.turnMemory()

    companion object {
        fun create(weather: LocalWeatherContext? = null, webSearch: WebSearchContext? = null): LocalReplyContext? =
            if (weather == null && webSearch == null) null else LocalReplyContext(weather, webSearch)
    }
}

internal suspend fun LocalReplyContext?.withReplyContext(prompt: String): String = this?.withPrompt(prompt) ?: prompt

internal suspend fun LocalReplyContext?.withReplyContextAndDeviceTime(prompt: String): String {
    val modelPrompt = withReplyContext(prompt)
    val timeRequest = if (this?.webSearch != null) prompt else modelPrompt
    return localPromptWithDeviceTime(modelPrompt, requestText = timeRequest)
}

internal inline fun LocalReplyContext?.routeUserActions(route: () -> Unit) {
    if (this?.allowsModelTools != false) route()
}

internal fun LocalReplyContext?.finalReplyWithContext(reply: String): String = this?.finalReply(reply) ?: reply
internal fun LocalReplyContext?.partialReplyWithContext(reply: String): String = this?.partialReply(reply) ?: reply
