package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import io.github.ninbyo02.lami.litert.LiteRtLmModelCapabilities
import io.github.ninbyo02.lami.local.LocalLiteRtContexts
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelImport
import io.github.ninbyo02.lami.ui.model.InferenceStats
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class LiteRtMediaBackend {
    CPU, GPU, NPU;

    fun engineBackend(nativeLibraryDir: String? = null): Backend = when (this) {
        CPU -> Backend.CPU()
        GPU -> Backend.GPU()
        NPU -> Backend.NPU(nativeLibraryDir = requireNotNull(nativeLibraryDir))
    }

    fun isAllowedBy(constraint: String?): Boolean = constraint.isNullOrBlank() ||
        constraint.split(',').any { it.trim().equals(name, ignoreCase = true) }
}

internal data class LiteRtMediaBackends(
    val image: LiteRtMediaBackend?,
    val audio: LiteRtMediaBackend?,
)

internal data class LiteRtMediaReply(
    val text: String,
    val backend: LiteRtMediaBackend,
    val stats: InferenceStats?,
)

internal fun LiteRtLmModelCapabilities.targetsSm8750(deviceSoc: String, knownPackageName: Boolean): Boolean {
    if (!requiresAcceleratorDispatch || !deviceSoc.equals("SM8750", ignoreCase = true)) return false
    if (acceleratorManufacturer == null && acceleratorSocModel == null) return knownPackageName
    return acceleratorManufacturer.equals("Qualcomm", ignoreCase = true) &&
        acceleratorSocModel.equals(deviceSoc, ignoreCase = true)
}

internal fun LiteRtLmModelCapabilities.mediaBackends(): LiteRtMediaBackends {
    fun cpuOrGpu(constraint: String?): LiteRtMediaBackend? =
        listOf(LiteRtMediaBackend.CPU, LiteRtMediaBackend.GPU).firstOrNull { it.isAllowedBy(constraint) }
    return LiteRtMediaBackends(
        image = if (supportsImage && !imageRequiresAcceleratorDispatch) cpuOrGpu(imageEncoderBackendConstraint) else null,
        audio = if (supportsAudio && !audioRequiresAcceleratorDispatch) cpuOrGpu(audioEncoderBackendConstraint) else null,
    )
}

internal data class LiteRtLmMediaRoute(
    val modelPath: String,
    val textBackends: List<LiteRtMediaBackend>,
    val mediaBackends: LiteRtMediaBackends,
    private val maxNumTokens: Int? = null,
) {
    suspend fun generate(
        context: Context,
        text: String,
        initialTurns: List<LocalConversationTurn>,
        imageFiles: List<File>,
        audioFile: File?,
        claimRetry: ((Exception) -> Boolean)? = null,
        onPartial: (String) -> Unit,
        systemInstruction: String = LocalConversationPolicy.SYSTEM_INSTRUCTION,
    ): LiteRtMediaReply = withContext(Dispatchers.IO) {
        val usesImages = imageFiles.isNotEmpty() || initialTurns.any { it.imageFilePaths.isNotEmpty() }
        val usesAudio = audioFile != null || initialTurns.any { it.audioFilePath != null }
        val visionBackend = if (usesImages) requireNotNull(mediaBackends.image).engineBackend() else null
        val audioBackend = if (usesAudio) requireNotNull(mediaBackends.audio).engineBackend() else null
        val contents = NpuImageInputPolicy.contents(
            text, imageFiles.map { it.absolutePath }, audioFile?.absolutePath, restoredTurns = initialTurns,
        )
        val conversationConfig = LocalConversationPolicy.conversationConfig(initialTurns, systemInstruction = systemInstruction)
        var failure: Exception? = null

        for (backend in textBackends) {
            val previousFailure = failure
            if (previousFailure != null && claimRetry != null &&
                !withContext(Dispatchers.Main.immediate) { claimRetry(previousFailure) }
            ) throw previousFailure
            val answer = StringBuilder()
            try {
                val cacheDir = context.cacheDir.resolve("litertlm_media").apply { mkdirs() }
                val decodeMetrics = Engine(
                    EngineConfig(
                        modelPath = modelPath,
                        backend = backend.engineBackend(context.applicationInfo.nativeLibraryDir),
                        visionBackend = visionBackend,
                        audioBackend = audioBackend,
                        maxNumTokens = maxNumTokens,
                        maxNumImages = NpuImageInputPolicy.MAX_IMAGES.takeIf { usesImages },
                        cacheDir = cacheDir.absolutePath,
                    ),
                ).use { engine ->
                    enableLiteRtLmBenchmarkMetrics()
                    if (backend == LiteRtMediaBackend.NPU) {
                        LocalModelImport.initializeNpuModel(context, modelPath, engine::initialize)
                    } else {
                        engine.initialize()
                    }
                    LocalLiteRtContexts.track(engine)
                    try {
                        engine.createConversation(conversationConfig).use { conversation ->
                            try {
                                conversation.sendMessageAsync(contents, LocalConversationPolicy.generationExtraContext)
                                    .collect { message ->
                                        currentCoroutineContext().ensureActive()
                                        val chunk = message.contents.contents.filterIsInstance<Content.Text>()
                                            .joinToString(separator = "") { it.text }
                                        if (chunk.isNotEmpty()) {
                                            answer.append(chunk)
                                            withContext(Dispatchers.Main.immediate) { onPartial(chunk) }
                                        }
                                    }
                            } catch (cancelled: CancellationException) {
                                runCatching { conversation.cancelProcess() }
                                throw cancelled
                            }
                            if (answer.isNotBlank()) conversation.completedDecodeMetrics() else null
                        }
                    } finally {
                        LocalLiteRtContexts.untrack(engine)
                    }
                }
                val reply = answer.toString().trim()
                if (reply.isNotEmpty()) {
                    val stats = decodeMetrics?.let {
                        InferenceStats(
                            modelName = File(modelPath).name,
                            outputTokens = it.outputTokens,
                            tokensPerSecond = it.tokensPerSecond,
                            generationDurationNs = it.durationNs,
                            decodeDurationMs = it.durationNs?.div(1_000_000L),
                            tokenCountMode = "native_reported",
                        )
                    }
                    return@withContext LiteRtMediaReply(reply, backend, stats)
                }
                failure = IllegalStateException("LiteRT-LM returned no text for the attachment")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                if (answer.isNotBlank()) throw exception
                failure = exception
            }
        }
        throw checkNotNull(failure)
    }

    companion object {
        fun resolve(
            modelPath: String,
            capabilities: LiteRtLmModelCapabilities,
            preference: PreferredBackendDryRunSetting,
            allowTextOnly: Boolean = false,
        ): LiteRtLmMediaRoute? {
            if (capabilities.requiresAcceleratorDispatch) return null
            val candidates = when (preference) {
                PreferredBackendDryRunSetting.DEFAULT -> listOf(LiteRtMediaBackend.GPU, LiteRtMediaBackend.CPU)
                PreferredBackendDryRunSetting.GPU -> listOf(LiteRtMediaBackend.GPU)
                PreferredBackendDryRunSetting.CPU -> listOf(LiteRtMediaBackend.CPU)
                PreferredBackendDryRunSetting.NPU, PreferredBackendDryRunSetting.QUALCOMM_QNN_NPU -> return null
            }.filter { it.isAllowedBy(capabilities.backendConstraint) }
            val mediaBackends = capabilities.mediaBackends()
            if (candidates.isEmpty() || (!allowTextOnly && mediaBackends.image == null && mediaBackends.audio == null)) return null
            return LiteRtLmMediaRoute(modelPath, candidates, mediaBackends)
        }
    }
}
