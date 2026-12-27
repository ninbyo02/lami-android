package io.github.ninbyo02.lami.skills

/** Retrieval belongs to the submitting turn; inference backends consume the same evidence. */
interface RetrievedReplyContext {
    val requiresFinalValidation: Boolean get() = false
    val modelInstructions: String? get() = null
    val allowsModelTools: Boolean get() = true
    suspend fun withUserPrompt(prompt: String): String

    /** For backends that accept one text prompt. Role-aware backends send the parts separately. */
    suspend fun withPrompt(prompt: String): String {
        val userPrompt = withUserPrompt(prompt)
        return modelInstructions?.let { "$it\n\n$userPrompt" } ?: userPrompt
    }

    fun finalReply(reply: String): String
}
