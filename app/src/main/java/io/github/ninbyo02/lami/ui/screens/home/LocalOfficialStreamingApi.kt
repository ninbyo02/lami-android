package io.github.ninbyo02.lami.ui.screens.home

import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import io.github.ninbyo02.lami.local.LocalLiteRtContexts
import kotlinx.coroutines.flow.Flow

internal interface LocalOfficialStreamingEngine {
    /** The underlying resource is used for diagnostics and the existing close policy. */
    val resource: AutoCloseable
    fun initialize()
    fun isInitialized(): Boolean
    fun createConversation(config: ConversationConfig): LocalOfficialStreamingConversation
}

internal interface LocalOfficialStreamingConversation {
    val resource: AutoCloseable
    fun sendMessageAsync(prompt: String, imageFilePaths: List<String>): Flow<Message>
    fun cancelProcess()
}

internal class LiteRtOfficialStreamingEngine(config: EngineConfig) : LocalOfficialStreamingEngine {
    private val engine = Engine(config)
    override val resource: AutoCloseable get() = engine

    override fun initialize() {
        enableLiteRtLmBenchmarkMetrics()
        engine.initialize()
        LocalLiteRtContexts.track(engine)
    }

    override fun isInitialized(): Boolean = engine.isInitialized()

    override fun createConversation(config: ConversationConfig): LocalOfficialStreamingConversation =
        LiteRtOfficialStreamingConversation(engine.createConversation(config))
}

private class LiteRtOfficialStreamingConversation(
    private val conversation: Conversation,
) : LocalOfficialStreamingConversation {
    override val resource: AutoCloseable get() = conversation

    override fun sendMessageAsync(prompt: String, imageFilePaths: List<String>): Flow<Message> =
        if (imageFilePaths.isNotEmpty()) {
            conversation.sendMessageAsync(
                buildLiteRtLmContents(prompt, imageFilePaths),
                LocalConversationPolicy.generationExtraContext,
            )
        } else {
            conversation.sendMessageAsync(prompt, LocalConversationPolicy.generationExtraContext)
        }

    override fun cancelProcess() {
        conversation.cancelProcess()
    }
}
