package io.github.ninbyo02.lami.tts

import android.content.Context
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

enum class VoiceEngineType { ANDROID, NEURAL_EXPERIMENTAL }

internal fun String?.isSupertonicLight5Voice(): Boolean =
    this == LamiSupertonicNpuBundle.CPU_MODEL_ID || this == LamiSupertonicNpuBundle.MODEL_ID ||
        this == LamiSupertonicGpuBundle.MODEL_ID

internal fun String?.usesShortChatPhrases(): Boolean = isSupertonicLight5Voice()

internal fun String?.supportsNpuStreamingSpeech(): Boolean =
    this == QWEN_LAMI_REALTIME_VOICE_MODEL_ID || usesShortChatPhrases()

internal fun String?.supportsChatModelPrewarm(): Boolean =
    usesShortChatPhrases() || this == SUPERTONIC_SARAH_MODEL_ID || this == QWEN_LAMI_REALTIME_VOICE_MODEL_ID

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
        startupPreload: LamiLight5GpuStartupPreload? = null,
    ): LamiSelectedVoiceEngine {
        val app = context.applicationContext
        val playback = createAvatarVoicePlayback(app)
        return LamiSelectedVoiceEngine(selections, create = { modelId ->
            LamiPostalPronunciation.prepareInBackground(app.cacheDir)
            if (modelId == ANDROID_VOICE_MODEL_ID) {
                AndroidTtsController(app, requireOfflineJapanese = false, playback = playback)
            } else {
                val readAhead = modelId.supportsChatReplyStream()
                LamiChatModelVoiceEngine(
                    context = app,
                    modelId = modelId,
                    fallback = { AndroidTtsController(app, requireOfflineJapanese = true, playback = playback) },
                    resolveModel = {
                        withContext(Dispatchers.IO) {
                            if (modelId == QWEN_LAMI_GPU_VOICE_MODEL_ID || modelId == QWEN_LAMI_REALTIME_VOICE_MODEL_ID) {
                                qwenAuditionModels(app, normalChatPlayback = true).firstOrNull { it.id == modelId }
                            } else if (modelId.usesShortChatPhrases()) {
                                resolveSupertonicChatModel(app, modelId)
                            } else {
                                resolveVoiceAuditionModel(app, modelId)
                            }
                        }
                    },
                    idleRetentionMillis = chatVoiceIdleRetentionMillis(modelId),
                    readAheadCompleteReply = readAhead,
                    playPcm = { chunks, started ->
                        currentCoroutineContext().ensureActive()
                        requireNotNull(playback.begin(LiveVoiceOutput.PCM_REPLY)).use { owner ->
                            withContext(owner) {
                                if (playPcm == null || currentCoroutineContext()[SpeechOutputAuthorization] != null) {
                                    playVoicePcm(chunks, started, prepareTrackBeforePcm = readAhead, mediaContext = app)
                                }
                                else playPcm(chunks, started)
                            }
                        }
                    },
                    startupPreload = startupPreload.takeIf { modelId == LamiSupertonicGpuBundle.MODEL_ID },
                    animateSentencePauses = modelId.usesShortChatPhrases(),
                )
            }
        }, playback = playback)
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

    fun availability(context: Context, engine: TtsEngineChoice): TtsEngineAvailability {
        if (engine == TtsEngineChoice.ANDROID) return TtsEngineAvailability(engine, true, "端末に設定された音声を使えます")
        return try {
            val factory = Class.forName("io.github.ninbyo02.lami.tts.LamiNeuralChatVoiceFactory")
            factory.getMethod("availability", Context::class.java, TtsEngineChoice::class.java)
                .invoke(null, context.applicationContext, engine) as TtsEngineAvailability
        } catch (_: ClassNotFoundException) {
            TtsEngineAvailability(engine, false, "このビルドには含まれていません")
        } catch (_: Exception) {
            TtsEngineAvailability(engine, false, "音声モデルを確認できませんでした")
        }
    }

    /** Explicit choices never substitute another engine or voice on failure. */
    internal fun createSelected(context: Context, engine: TtsEngineChoice): LamiVoiceEngine {
        // Kokoro's settings readiness hashes the whole model. Creation checks
        // the manifest and the resident worker verifies the bytes before load.
        if (engine != TtsEngineChoice.KOKORO) {
            val available = availability(context, engine)
            check(available.available) { available.message }
        }
        if (engine == TtsEngineChoice.ANDROID) return AndroidTtsController(context.applicationContext)
        val factory = try {
            Class.forName("io.github.ninbyo02.lami.tts.LamiNeuralChatVoiceFactory")
        } catch (_: ClassNotFoundException) {
            error("このビルドには${engine.label}が含まれていません")
        }
        return factory.getMethod("createSelected", Context::class.java, TtsEngineChoice::class.java)
            .invoke(null, context.applicationContext, engine) as? LamiVoiceEngine
            ?: error("${engine.label}の音声モデルを起動できませんでした")
    }
}
