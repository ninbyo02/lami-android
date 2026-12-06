package io.github.ninbyo02.lami.tts

import android.content.Context
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

enum class VoiceEngineType { ANDROID, NEURAL_EXPERIMENTAL }

internal fun String?.usesShortChatPhrases(): Boolean =
    this == LamiSupertonicNpuBundle.CPU_MODEL_ID || this == LamiSupertonicNpuBundle.MODEL_ID

internal fun String?.supportsNpuStreamingSpeech(): Boolean =
    this == QWEN_LAMI_REALTIME_VOICE_MODEL_ID || this == LamiSupertonicNpuBundle.CPU_MODEL_ID ||
        this == LamiSupertonicNpuBundle.MODEL_ID

internal fun String?.supportsChatModelPrewarm(): Boolean =
    this == LamiSupertonicNpuBundle.CPU_MODEL_ID || this == LamiSupertonicNpuBundle.MODEL_ID ||
        this == QWEN_LAMI_REALTIME_VOICE_MODEL_ID

internal fun String?.supportsChatReplyStream(): Boolean =
    supportsChatModelPrewarm() || this == QWEN_LAMI_VOICE_MODEL_ID || this == QWEN_LAMI_GPU_VOICE_MODEL_ID

data class LamiNeuralModelBundle(val root: File) {
    companion object {
        val REQUIRED_FILES = listOf(
            "stateless-28-int4-cache64.pte",
            "cp-stateless-fp32-cache32.pte",
            "projected-text-bf16.pt",
            "tts-io-bf16.safetensors",
            "speech-decoder-only-bf16.safetensors",
        )
        fun managed(context: Context) = LamiNeuralModelBundle(
            context.applicationContext.filesDir.resolve("local_models/lami_tts")
        )
    }
    fun missingFiles(): List<String> = REQUIRED_FILES.filterNot { root.resolve(it).isFile }
    val isComplete: Boolean get() = missingFiles().isEmpty()
}

object LamiVoiceEngineFactory {
    internal fun createForChat(
        context: Context,
        selections: Flow<String>,
        playPcm: (suspend (ReceiveChannel<FloatArray>, CompletableDeferred<Long>) -> Unit)? = null,
    ): LamiSelectedVoiceEngine {
        val app = context.applicationContext
        return LamiSelectedVoiceEngine(selections, create = { modelId ->
            if (modelId == ANDROID_VOICE_MODEL_ID) {
                AndroidTtsController(app)
            } else {
                val readAhead = modelId.supportsChatReplyStream()
                LamiChatModelVoiceEngine(
                    context = app,
                    modelId = modelId,
                    fallback = { AndroidTtsController(app, requireOfflineJapanese = true) },
                    resolveModel = {
                        withContext(Dispatchers.IO) {
                            if (modelId == QWEN_LAMI_GPU_VOICE_MODEL_ID || modelId == QWEN_LAMI_REALTIME_VOICE_MODEL_ID) {
                                qwenAuditionModels(app, normalChatPlayback = true).firstOrNull { it.id == modelId }
                            } else if (modelId == LamiSupertonicNpuBundle.CPU_MODEL_ID || modelId == LamiSupertonicNpuBundle.MODEL_ID) {
                                supertonicAuditionModels(app, normalChatPlayback = true).firstOrNull { it.id == modelId }
                            } else {
                                resolveVoiceAuditionModel(app, modelId)
                            }
                        }
                    },
                    idleRetentionMillis = chatVoiceIdleRetentionMillis(modelId),
                    readAheadCompleteReply = readAhead,
                    playPcm = playPcm ?: { chunks, started ->
                        playVoicePcm(chunks, started, prepareTrackBeforePcm = readAhead)
                    },
                )
            }
        })
    }

    fun create(context: Context, requested: VoiceEngineType = VoiceEngineType.ANDROID): LamiVoiceEngine {
        val app = context.applicationContext
        if (requested == VoiceEngineType.NEURAL_EXPERIMENTAL) {
            val bundle = LamiNeuralModelBundle.managed(app)
            if (bundle.isComplete) {
                return LamiNeuralVoiceEngine(app, bundle)
            }
        }
        return AndroidTtsController(app)
    }
}
