package io.github.ninbyo02.lami.geniex

import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LLMTokenCallback
import com.geniex.sdk.bean.LlmApplyChatTemplateOutput
import com.geniex.sdk.bean.LlmGenerateResult
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.VlmCapabilities
import com.geniex.sdk.bean.VlmChatMessage
import com.geniex.sdk.bean.VlmCreateInput
import java.io.Closeable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext

internal class GenieXVlmSession(input: VlmCreateInput) : Closeable {
    private val native = GenieXVlmNative(input)

    val capabilities: VlmCapabilities get() = native.capabilities

    fun applyChatTemplate(messages: Array<VlmChatMessage>): LlmApplyChatTemplateOutput =
        native.applyChatTemplate(messages)

    fun injectMediaPathsToConfig(messages: Array<VlmChatMessage>, config: GenerationConfig): GenerationConfig {
        val (images, audio) = native.extractMediaPaths(messages)
        return config.copy(
            imagePaths = images.takeIf { it.isNotEmpty() },
            imageCount = images.size,
            audioPaths = audio.takeIf { it.isNotEmpty() },
            audioCount = audio.size,
        )
    }

    fun generateStreamFlow(prompt: String, config: GenerationConfig): Flow<LlmStreamResult> = callbackFlow {
        withContext(Dispatchers.IO) {
            native.generate(prompt, config, object : LLMTokenCallback {
                override fun onToken(token: String): Boolean = trySend(LlmStreamResult.Token(token)).isSuccess

                override fun onComplete(result: LlmGenerateResult) {
                    trySend(LlmStreamResult.Completed(result.profileData))
                }
            })
        }
        // GenieX invokes completion before the blocking JNI call returns.
        channel.close()
    }

    suspend fun stopStream() = withContext(Dispatchers.IO) { native.stopStream() }

    fun reset() = native.reset()

    override fun close() = native.close()
}
