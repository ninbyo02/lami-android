package io.github.ninbyo02.lami.skills

/** Retrieval belongs to the submitting turn; inference backends consume the same evidence. */
interface RetrievedReplyContext {
    val requiresFinalValidation: Boolean get() = false
    suspend fun withPrompt(prompt: String): String
    fun finalReply(reply: String): String
}
