package io.github.ninbyo02.lami.ui.screens.home

import com.google.ai.edge.litertlm.Contents
import io.github.ninbyo02.lami.conversation.ConversationStyleSettings
import io.github.ninbyo02.lami.conversation.NEUTRAL_STYLE
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext

internal object LocalConversationPolicy {
    const val SYSTEM_INSTRUCTION = NaturalConversationPolicy.LOCAL_INSTRUCTIONS
    // Some of the existing LiteRT reflection entry points are synchronous. A coroutine
    // context element scopes the immutable user-answer instruction across dispatchers,
    // restores it on cancellation, and leaves independently launched tools unchanged.
    private val answerInstruction = ThreadLocal<String?>()
    private data class AnswerStyles(val config: ConversationStyleSettings, val live: Boolean) {
        fun instruction(path: String?): String {
            val style = config.resolveForModel(ConversationStyleSettings.localIdentity(path))
            return if (live && style.id != NEUTRAL_STYLE) liveConversationInstructions(style, local = true)
            else NaturalConversationPolicy.forLocalPersistent(style)
        }
    }
    private val answerStyles = ThreadLocal<AnswerStyles?>()
    fun currentSystemInstruction(modelPath: String? = null): String =
        modelPath?.let { answerStyles.get()?.instruction(it) } ?: answerInstruction.get() ?: SYSTEM_INSTRUCTION

    suspend fun <T> withAnswerStyles(config: ConversationStyleSettings, path: String?, live: Boolean, block: suspend () -> T): T {
        val styles = AnswerStyles(config, live)
        return withContext(answerStyles.asContextElement(styles) + answerInstruction.asContextElement(styles.instruction(path))) { block() }
    }

    suspend fun <T> withAnswerInstruction(instruction: String, block: suspend () -> T): T =
        withContext(answerInstruction.asContextElement(instruction)) { block() }

    const val PROMPT_TEMPLATE_OWNER = "model_metadata"
    const val PROMPT_TEMPLATE_EVALUATOR = "litert_lm_conversation_api"
    const val CONVERSATION_API_USED = true
    const val APP_TEMPLATE_USED = false
    const val TEMPLATE_OWNERSHIP_UNIFIED = true
    const val SAMPLER_PROFILE = "lami_stable_v1"
    const val SAMPLER_TOP_K = 40
    const val SAMPLER_TOP_P = 0.9
    const val SAMPLER_TEMPERATURE = 0.3
    const val SAMPLER_SEED = 42
    const val THINKING_ENABLED = false

    val generationExtraContext: Map<String, Any> =
        mapOf("enable_thinking" to THINKING_ENABLED)

    fun promptTemplateOwnershipDiagnostics(): String = listOf(
        "prompt_template_owner=$PROMPT_TEMPLATE_OWNER",
        "prompt_template_evaluator=$PROMPT_TEMPLATE_EVALUATOR",
        "conversation_api_used=$CONVERSATION_API_USED",
        "app_template_used=$APP_TEMPLATE_USED",
        "template_ownership_unified=$TEMPLATE_OWNERSHIP_UNIFIED",
    ).joinToString(" ")

    val samplerConfig: SamplerConfig
        get() = SamplerConfig(
            topK = SAMPLER_TOP_K,
            topP = SAMPLER_TOP_P,
            temperature = SAMPLER_TEMPERATURE,
            seed = SAMPLER_SEED,
        )

    fun conversationConfig(
        initialTurns: List<LocalConversationTurn> = emptyList(),
        samplerOverride: SamplerConfig? = null,
        includeMediaInHistory: Boolean = false,
        systemInstruction: String = currentSystemInstruction(),
    ): ConversationConfig = ConversationConfig(
        systemInstruction = Contents.of(systemInstruction),
        initialMessages = LocalConversationHistoryPolicy.bounded(initialTurns).map { turn ->
            when (turn.role) {
                LocalConversationRole.USER -> Message.user(
                    if (includeMediaInHistory) NpuImageInputPolicy.contents(turn.text, turn.imageFilePaths)
                    else Contents.of(NpuImageInputPolicy.effectivePrompt(turn.text,
                        hasImages = turn.imageFilePaths.isNotEmpty(), hasAudio = turn.audioFilePath != null)),
                )
                LocalConversationRole.MODEL -> Message.model(turn.text)
            }
        },
        samplerConfig = samplerOverride ?: samplerConfig,
    )
}
