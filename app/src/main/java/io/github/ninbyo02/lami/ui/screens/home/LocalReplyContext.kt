package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.RetrievedReplyContext
import io.github.ninbyo02.lami.skills.web.WebSearchContext

/** Retrieval is completed before web answer streaming. Forecasts retain their existing full-reply validation. */
internal class LocalReplyContext private constructor(
    private val weather: LocalWeatherContext?,
    val webSearch: WebSearchContext?,
) : RetrievedReplyContext {
    override val requiresFinalValidation: Boolean get() = weather != null || webSearch?.requiresFinalValidation == true
    suspend fun note(): String = listOfNotNull(weather?.note(), webSearch?.note()).joinToString("\n\n")
    override suspend fun withPrompt(prompt: String): String = "${note()}\n\nユーザーの質問：\n$prompt"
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

internal suspend fun LocalReplyContext?.withReplyContext(prompt: String): String =
    this?.withPrompt(prompt) ?: prompt

internal fun LocalReplyContext?.finalReplyWithContext(reply: String): String = this?.finalReply(reply) ?: reply
internal fun LocalReplyContext?.partialReplyWithContext(reply: String): String = this?.partialReply(reply) ?: reply
