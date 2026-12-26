package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.litert.LiteRtLmModelCapabilities
import io.github.ninbyo02.lami.local.LocalLiteRtContexts
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelImport
import io.github.ninbyo02.lami.ui.text.MarkdownStreamingMode
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class NpuKotlinConversationProductAttempt(
    val result: NpuStandardRouteS1Result? = null,
    val failureReason: String = "",
    val engineReused: Boolean = false,
    val conversationReused: Boolean = false,
    val nativeStreamingUsed: Boolean = false,
    val nativeStreamingChunkCount: Int = 0,
    val streamingChunkCount: Int = 0,
    val timeToFirstNativeChunkMs: Long? = null,
    val timeToFirstChunkMs: Long? = null,
    val videoCheckReply: String? = null,
) {
    val succeeded: Boolean
        get() = result?.successCriteriaMet == true
}

internal const val NPU_ENGINE_CREATE_MAX_ATTEMPTS = 2
internal const val NPU_ENGINE_CREATE_RETRY_DELAY_MS = 500L

internal fun shouldRetryNpuEngineCreateFailure(
    attemptNumber: Int,
    throwable: Throwable,
): Boolean {
    if (attemptNumber >= NPU_ENGINE_CREATE_MAX_ATTEMPTS) return false
    if (throwable.javaClass.simpleName != "LiteRtLmJniException") return false
    return throwable.message.orEmpty().contains("Failed to create engine", ignoreCase = true)
}

/** Throttle visible updates, but deliver the latest safe text when native streaming reaches EOS. */
internal class NpuConversationStreamingPartials(
    private val inputPrompt: String,
    private val startedAtMs: Long,
    private val onPartial: (String) -> Unit,
    private val dispatchIntervalMs: Long = 100L,
) {
    var chunkCount: Int = 0
        private set
    var timeToFirstChunkMs: Long? = null
        private set
    private var lastDispatchMs: Long? = null
    private var lastDispatchedText: String? = null

    fun offer(accumulated: String, nowMs: Long) = dispatch(accumulated, nowMs, force = false)

    /** Re-evaluate the final raw text; never flush a previously safe prefix of an unsafe result. */
    fun finish(accumulated: String, nowMs: Long) = dispatch(accumulated, nowMs, force = true)

    private fun dispatch(accumulated: String, nowMs: Long, force: Boolean) {
        val quality = evaluateNpuStandardRouteQualityCandidate(
            rawOutput = accumulated,
            sanitizedOutput = accumulated.trim(),
            inputPrompt = inputPrompt,
            conversationApiUsed = true,
        )
        val safePartial = quality.preparedOutput.takeIf {
            quality.status == NPU_S1_OUTPUT_QUALITY_CANDIDATE_PASS && it.isNotBlank()
        } ?: return
        if (safePartial == lastDispatchedText) return
        val previousDispatch = lastDispatchMs
        if (!force && previousDispatch != null && nowMs - previousDispatch < dispatchIntervalMs) return
        if (timeToFirstChunkMs == null) timeToFirstChunkMs = (nowMs - startedAtMs).coerceAtLeast(0L)
        chunkCount += 1
        lastDispatchMs = nowMs
        lastDispatchedText = safePartial
        onPartial(safePartial)
    }
}

internal object NpuKotlinConversationProductRoute : NpuConversationLifecycle {
    const val ROUTE_ID = "npu_kotlin_conversation_product_candidate_v1"
    const val NATIVE_PATCH_MARKER = "qairt244_kotlin_npu_conversation_sampler_v1"
    const val NPU_EVIDENCE = NpuStandardRouteS1Contract.NPU_BACKEND_EVIDENCE
    private const val PARTIAL_UI_DISPATCH_INTERVAL_MS = 16L
    private const val GENERATION_TELEMETRY_FILE_NAME = "npu_kotlin_conversation_generation_telemetry.txt"

    private val mutex = Mutex()
    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var appInForeground = true
    private var backgroundedAtElapsedMs: Long? = null
    private var lastUsedAtElapsedMs: Long? = null
    private var backgroundReleaseJob: Job? = null
    private var engine: Engine? = null
    private var engineModelPath: String? = null
    private var engineVisionEnabled = false
    private var engineAudioEnabled = false
    private var conversation: Conversation? = null
    private var conversationChatId: Int? = null
    private var conversationInstruction: String? = null
    private var unsafeReleaseFailure: LocalImageReleaseException? = null

    val enabled: Boolean
        get() = (BuildConfig.DEBUG || BuildConfig.STANDARD_NPU_RUNTIME_ENABLED) &&
            (BuildConfig.CURRENT_FLAVOR == "standard" || BuildConfig.CUSTOM_BUILD_EXPERIMENT)

    suspend fun run(
        context: Context,
        chatId: Int,
        userPrompt: String,
        initialTurns: List<LocalConversationTurn>,
        selectedModelFile: String?,
        requestedMaxOutputTokens: Int,
        imageFilePaths: List<String> = emptyList(),
        audioFilePath: String? = null,
        markdownStreamingMode: MarkdownStreamingMode = MarkdownStreamingMode.DEFAULT,
        onPartial: ((String) -> Unit)? = null,
        trace: (String) -> Unit = {},
        videoCheck: Boolean = false,
        retainConversation: Boolean = true,
    ): NpuKotlinConversationProductAttempt = withContext(Dispatchers.IO) {
        if (!enabled) {
            return@withContext NpuKotlinConversationProductAttempt(
                failureReason = "kotlin_conversation_product_route_disabled",
            )
        }
        val prompt = NpuImageInputPolicy.effectivePrompt(
            userPrompt,
            imageFilePaths.isNotEmpty(),
            hasAudio = audioFilePath != null,
        )
        if (prompt.isBlank()) {
            return@withContext NpuKotlinConversationProductAttempt(
                failureReason = "blank_prompt",
            )
        }
        val modelPath = selectedModelFile?.trim().orEmpty()
        val modelFile = File(modelPath)
        if (!modelFile.isFile || modelFile.length() <= 0L) {
            return@withContext NpuKotlinConversationProductAttempt(
                failureReason = "npu_model_unavailable",
            )
        }

        mutex.withLock {
            unsafeReleaseFailure?.let { throw it }
            currentCoroutineContext().ensureActive()
            maybeReleaseExpiredLocked(SystemClock.elapsedRealtime(), trace)
            var engineReused = false
            var conversationReused = false
            try {
                val sameEngineModel = engineModelPath == modelPath
                val knownPackage = NpuImageInputPolicy.isSm8750Package(modelPath)
                val maxNumTokens = NPU_S1_PERSISTENT_ENGINE_OFFICIAL_TOTAL_TOKEN_LIMIT.takeIf { knownPackage }
                val visionEnabled = imageFilePaths.isNotEmpty() || initialTurns.any { it.imageFilePaths.isNotEmpty() } ||
                    (engineVisionEnabled && sameEngineModel)
                val audioEnabled = audioFilePath != null || initialTurns.any { it.audioFilePath != null } ||
                    (engineAudioEnabled && sameEngineModel)
                val media = if (visionEnabled || audioEnabled) {
                    LiteRtLmModelCapabilities.inspect(modelFile)?.takeIf { capabilities ->
                        capabilities.targetsSm8750(Build.SOC_MODEL, knownPackage)
                    }?.mediaBackends()
                } else {
                    null
                }
                val imageExecutor = media?.image.takeIf { visionEnabled }
                val audioExecutor = media?.audio.takeIf { audioEnabled }
                if ((visionEnabled && imageExecutor == null) || (audioEnabled && audioExecutor == null)) {
                    return@withLock NpuKotlinConversationProductAttempt(
                        failureReason = if (audioEnabled && audioExecutor == null) "npu_audio_model_unsupported" else "npu_image_model_unsupported",
                    )
                }
                if (engineModelPath != null && !sameEngineModel) {
                    closeLocked("model_changed", trace)
                }
                if (engine != null && (visionEnabled != engineVisionEnabled || audioEnabled != engineAudioEnabled)) {
                    closeLocked("multimodal_configuration_changed", trace)
                }
                val instruction = LocalConversationPolicy.currentSystemInstruction(modelPath)
                if (conversation != null && (conversationChatId != chatId || conversationInstruction != instruction)) {
                    closeConversationLocked(if (conversationChatId != chatId) "chat_changed" else "conversation_style_changed", trace)
                }
                val contents = NpuImageInputPolicy.contents(
                    prompt, imageFilePaths, audioFilePath,
                    restoredTurns = if (conversation == null) initialTurns else emptyList(),
                )
                if (engine == null) {
                    val cacheDir = context.applicationContext.cacheDir
                        .resolve("litertlm_npu_product_candidate")
                        .apply { mkdirs() }
                    val startedAt = SystemClock.elapsedRealtime()
                    val activeEngine = Engine(
                        EngineConfig(
                            modelPath = modelPath,
                            backend = Backend.NPU(context.applicationInfo.nativeLibraryDir),
                            visionBackend = imageExecutor?.engineBackend(),
                            audioBackend = audioExecutor?.engineBackend(),
                            maxNumTokens = maxNumTokens,
                            maxNumImages = NpuImageInputPolicy.MAX_IMAGES.takeIf { visionEnabled },
                            cacheDir = cacheDir.absolutePath,
                        ),
                    )
                    engine = activeEngine
                    enableLiteRtLmBenchmarkMetrics()
                    LocalModelImport.initializeNpuModel(context, modelPath, activeEngine::initialize)
                    LocalLiteRtContexts.track(activeEngine)
                    engineModelPath = modelPath
                    engineVisionEnabled = visionEnabled
                    engineAudioEnabled = audioEnabled
                    trace("$ROUTE_ID engine_created_ms=${SystemClock.elapsedRealtime() - startedAt}")
                } else {
                    engineReused = true
                    trace("$ROUTE_ID engine_reused=true")
                }

                if (conversation == null) {
                    val activeEngine = requireNotNull(engine)
                    conversation = activeEngine.createConversation(
                        LocalConversationPolicy.conversationConfig(initialTurns, systemInstruction = instruction),
                    )
                    conversationChatId = chatId
                    conversationInstruction = instruction
                    trace("$ROUTE_ID conversation_created=true chat_id=$chatId initial_turns=${initialTurns.size}")
                } else {
                    conversationReused = true
                    trace("$ROUTE_ID conversation_reused=true chat_id=$chatId")
                }

                currentCoroutineContext().ensureActive()
                val activeConversation = requireNotNull(conversation)
                val audioInputCount = if (audioFilePath != null) 1 else 0
                val visionBackend = imageExecutor?.name ?: "none"
                val audioBackend = audioExecutor?.name ?: "none"
                trace(
                    "$ROUTE_ID image_input_count=${imageFilePaths.size} vision_backend=$visionBackend " +
                        "vision_adapter_backend=$visionBackend audio_input_count=$audioInputCount " +
                        "audio_backend=$audioBackend language_backend=NPU",
                )
                val sendStartedAt = SystemClock.elapsedRealtime()
                val streamingResult = if (onPartial != null) {
                    val builder = StringBuilder()
                    val appendContext = StreamingAppendContext()
                    var nativeChunkCount = 0
                    var firstNativeChunkMs: Long? = null
                    val visiblePartials = NpuConversationStreamingPartials(prompt, sendStartedAt, onPartial)
                    activeConversation.sendMessageAsync(
                        contents,
                        LocalConversationPolicy.generationExtraContext,
                    ).collect { message ->
                        currentCoroutineContext().ensureActive()
                        val chunk = renderStreamingMessageChunk(message)
                        if (!chunk.isNullOrEmpty() && isViableStreamingChunk(chunk)) {
                            nativeChunkCount += 1
                            if (firstNativeChunkMs == null) {
                                firstNativeChunkMs = (SystemClock.elapsedRealtime() - sendStartedAt)
                                    .coerceAtLeast(0L)
                            }
                            val appendableChunk = normalizeNpuConversationStreamingChunk(
                                accumulatedText = builder.toString(),
                                callbackText = chunk,
                            )
                            appendMarkdownStreamingChunk(
                                builder = builder,
                                extractedRaw = appendableChunk,
                                context = appendContext,
                                markdownStreamingMode = markdownStreamingMode,
                                appendTrace = trace,
                            )
                            if (builder.isNotEmpty()) {
                                visiblePartials.offer(builder.toString(), SystemClock.elapsedRealtime())
                            }
                        }
                    }
                    // collect must complete normally, and cancellation must still be
                    // inactive, before a throttled final update can reach the UI.
                    currentCoroutineContext().ensureActive()
                    visiblePartials.finish(builder.toString(), SystemClock.elapsedRealtime())
                    NpuConversationGenerationResult(
                        response = builder.toString().trim(),
                        durationMs = (SystemClock.elapsedRealtime() - sendStartedAt).coerceAtLeast(0L),
                        nativeStreamingUsed = true,
                        nativeStreamingChunkCount = nativeChunkCount,
                        streamingChunkCount = visiblePartials.chunkCount,
                        timeToFirstNativeChunkMs = firstNativeChunkMs,
                        timeToFirstChunkMs = visiblePartials.timeToFirstChunkMs,
                    )
                } else {
                    val message = activeConversation.sendMessage(
                        contents,
                        LocalConversationPolicy.generationExtraContext,
                    )
                    NpuConversationGenerationResult(
                        response = renderMessage(message).trim(),
                        durationMs = (SystemClock.elapsedRealtime() - sendStartedAt).coerceAtLeast(0L),
                    )
                }
                currentCoroutineContext().ensureActive()
                val sendMs = streamingResult.durationMs
                val response = streamingResult.response
                val decodeMetrics = if (response.isNotBlank() && !videoCheck) activeConversation.completedDecodeMetrics() else null
                if (videoCheck) {
                    closeConversationLocked("local-video-check-sample-finished", trace)
                    return@withLock NpuKotlinConversationProductAttempt(videoCheckReply = response)
                }
                if (!retainConversation) {
                    closeConversationLocked("turn-context-discarded", trace)
                }
                writeGenerationTelemetry(
                    context = context.applicationContext,
                    modelFile = modelFile,
                    prompt = prompt,
                    response = response,
                    durationMs = sendMs,
                    nativeChunkCount = streamingResult.nativeStreamingChunkCount,
                    visibleChunkCount = streamingResult.streamingChunkCount,
                    nativeTtftMs = streamingResult.timeToFirstNativeChunkMs,
                    visibleTtftMs = streamingResult.timeToFirstChunkMs,
                    imageInputCount = imageFilePaths.size,
                    visionBackend = visionBackend,
                    audioInputCount = audioInputCount,
                    audioBackend = audioBackend,
                    maxNumTokens = maxNumTokens,
                )
                if (response.isBlank()) {
                    closeLocked("blank_output", trace)
                    return@withLock NpuKotlinConversationProductAttempt(
                        failureReason = "kotlin_conversation_blank_output",
                        engineReused = engineReused,
                        conversationReused = conversationReused,
                    )
                }

                // Public Conversation API exposes no per-generation output cap. Report the
                // configured total capacity rather than a post-hoc prompt-dependent cap.
                val effectiveMaxOutputTokens = NPU_S1_PERSISTENT_ENGINE_OFFICIAL_TOTAL_TOKEN_LIMIT
                val mapped = NpuStandardRouteS1Mapper.map(
                    NpuStandardRouteS1RawResult(
                        status = NpuStandardRouteS1Contract.STATUS_SUCCESS,
                        success = true,
                        reason = NpuStandardRouteS1Contract.REASON_SUCCESS,
                        rawOutput = response,
                        sanitizedOutput = response,
                        qualityClassification = NpuStandardRouteS1Contract.QUALITY_NATURAL_JAPANESE,
                        runDecodeReached = true,
                        npuBackendEvidence = NPU_EVIDENCE,
                        fallbackUsed = false,
                        timeout = false,
                        freshCrash = false,
                        requestedMaxOutputTokens = requestedMaxOutputTokens,
                        effectiveMaxOutputTokens = effectiveMaxOutputTokens,
                        selectedModelName = modelFile.name,
                        selectedModelFile = modelPath,
                        npuModelEligible = true,
                        nativeDecodeMs = decodeMetrics?.durationNs?.div(1_000_000L),
                        nativeTokensPerSecond = decodeMetrics?.tokensPerSecond,
                        npuS1DecodeMs = sendMs,
                        npuS1NativeTtftMs = streamingResult.timeToFirstNativeChunkMs,
                        npuS1TtftMs = streamingResult.timeToFirstChunkMs,
                        npuS1OutputTokens = decodeMetrics?.outputTokens ?: NpuStandardRouteS1Contract.estimateOutputTokensFromText(response),
                        npuS1TokenCountMode = if (decodeMetrics != null) NpuStandardRouteS1Contract.TOKEN_COUNT_MODE_NATIVE_REPORTED
                            else NpuStandardRouteS1Contract.TOKEN_COUNT_MODE_ESTIMATED_CODE_POINTS,
                        inputPrompt = prompt,
                    ),
                )
                val unified = withConversationApiProvenance(mapped)
                if (!unified.successCriteriaMet) {
                    closeLocked("quality_gate_failed", trace)
                    return@withLock NpuKotlinConversationProductAttempt(
                        failureReason = "kotlin_conversation_quality_gate_failed:${unified.outputQualityCandidateReason}",
                        engineReused = engineReused,
                        conversationReused = conversationReused,
                    )
                }
                lastUsedAtElapsedMs = SystemClock.elapsedRealtime()
                if (!appInForeground) scheduleBackgroundReleaseLocked()
                trace("$ROUTE_ID success=true send_ms=$sendMs response_length=${response.length} native_streaming_used=${streamingResult.nativeStreamingUsed} native_streaming_chunk_count=${streamingResult.nativeStreamingChunkCount} visible_streaming_chunk_count=${streamingResult.streamingChunkCount} backend_ttft_ms=${streamingResult.timeToFirstNativeChunkMs ?: -1} lami_ttft_ms=${streamingResult.timeToFirstChunkMs ?: -1}")
                NpuKotlinConversationProductAttempt(
                    result = unified,
                    engineReused = engineReused,
                    conversationReused = conversationReused,
                    nativeStreamingUsed = streamingResult.nativeStreamingUsed,
                    nativeStreamingChunkCount = streamingResult.nativeStreamingChunkCount,
                    streamingChunkCount = streamingResult.streamingChunkCount,
                    timeToFirstNativeChunkMs = streamingResult.timeToFirstNativeChunkMs,
                    timeToFirstChunkMs = streamingResult.timeToFirstChunkMs,
                )
            } catch (cancelled: CancellationException) {
                trace("$ROUTE_ID cancelled=true")
                conversation?.let { activeConversation ->
                    runCatching { activeConversation.cancelProcess() }
                        .onSuccess { trace("$ROUTE_ID cancel_process=true") }
                        .onFailure { throwable ->
                            trace("$ROUTE_ID cancel_process=false error=${throwable.javaClass.simpleName}:${throwable.message.orEmpty()}")
                        }
                }
                closeLocked("cancelled", trace)
                throw cancelled
            } catch (throwable: Throwable) {
                val reason = "${throwable.javaClass.simpleName}:${throwable.message.orEmpty()}"
                trace("$ROUTE_ID failure=$reason")
                closeLocked("failure", trace)
                NpuKotlinConversationProductAttempt(
                    failureReason = "kotlin_conversation_failure:$reason",
                    engineReused = engineReused,
                    conversationReused = conversationReused,
                )
            }
        }
    }

    private suspend fun createNpuEngineWithBoundedRetry(
        context: Context,
        modelPath: String,
        visionEnabled: Boolean,
        trace: (String) -> Unit,
    ): Engine {
        val cacheDir = context.applicationContext.cacheDir
            .resolve("litertlm_npu_product_candidate")
            .apply { mkdirs() }
        for (attemptNumber in 1..NPU_ENGINE_CREATE_MAX_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            val startedAt = SystemClock.elapsedRealtime()
            var candidate: Engine? = null
            try {
                candidate = Engine(
                    EngineConfig(
                        modelPath = modelPath,
                        backend = Backend.NPU(context.applicationInfo.nativeLibraryDir),
                        visionBackend = if (visionEnabled) Backend.CPU() else null,
                        audioBackend = null,
                        maxNumTokens = NPU_S1_PERSISTENT_ENGINE_OFFICIAL_TOTAL_TOKEN_LIMIT,
                        maxNumImages = if (visionEnabled) NpuImageInputPolicy.MAX_IMAGES else null,
                        cacheDir = cacheDir.absolutePath,
                    ),
                )
                enableLiteRtLmBenchmarkMetrics()
                candidate.initialize()
                LocalLiteRtContexts.track(candidate)
                trace(
                    "$ROUTE_ID engine_created_ms=${SystemClock.elapsedRealtime() - startedAt} " +
                        "attempt=$attemptNumber retried=${attemptNumber > 1}",
                )
                return candidate
            } catch (cancelled: CancellationException) {
                if (visionEnabled) releaseLocalImageResources(null, candidate, {}, { candidate?.takeIf { it.isInitialized() }?.close() })
                else runCatching { candidate?.close() }
                throw cancelled
            } catch (throwable: Throwable) {
                if (visionEnabled) releaseLocalImageResources(null, candidate, {}, { candidate?.takeIf { it.isInitialized() }?.close() })
                else runCatching { candidate?.close() }
                val retry = shouldRetryNpuEngineCreateFailure(attemptNumber, throwable)
                trace(
                    "$ROUTE_ID engine_create_failed=true attempt=$attemptNumber retry=$retry " +
                        "error=${throwable.javaClass.simpleName}:${throwable.message.orEmpty()}",
                )
                if (!retry) throw throwable
                delay(NPU_ENGINE_CREATE_RETRY_DELAY_MS)
            }
        }
        error("NPU engine create retry loop exhausted")
    }

    private data class NpuConversationGenerationResult(
        val response: String,
        val durationMs: Long,
        val nativeStreamingUsed: Boolean = false,
        val nativeStreamingChunkCount: Int = 0,
        val streamingChunkCount: Int = 0,
        val timeToFirstNativeChunkMs: Long? = null,
        val timeToFirstChunkMs: Long? = null,
    )

    private fun withConversationApiProvenance(
        result: NpuStandardRouteS1Result,
    ): NpuStandardRouteS1Result {
        val owner = LocalConversationPolicy.PROMPT_TEMPLATE_OWNER
        val evaluator = LocalConversationPolicy.PROMPT_TEMPLATE_EVALUATOR
        return result.copy(
            promptTemplateOwner = owner,
            promptTemplateEvaluator = evaluator,
            conversationApiUsed = true,
            appTemplateUsed = false,
            templateOwnershipUnified = true,
            displayText = NpuStandardRouteS1Contract.displayText(
                selection = result.selection,
                status = result.status,
                reason = result.reason,
                rawOutput = result.rawOutput,
                sanitizedOutput = result.sanitizedOutput,
                qualityClassification = result.qualityClassification,
                runDecodeReached = result.runDecodeReached,
                npuBackendEvidence = result.npuBackendEvidence,
                fallbackUsed = result.fallbackUsed,
                timeout = result.timeout,
                freshCrash = result.freshCrash,
                selectedModelName = result.selectedModelName,
                selectedModelFile = result.selectedModelFile,
                npuModelEligible = result.npuModelEligible,
                timing = result.timing,
                nativeDiagnostics = result.nativeDiagnostics,
                inputPrompt = result.inputPrompt,
                promptTemplateOwner = owner,
                promptTemplateEvaluator = evaluator,
                conversationApiUsed = true,
                appTemplateUsed = false,
                templateOwnershipUnified = true,
            ),
        )
    }

    override suspend fun notifyAppForegrounded(nowElapsedMs: Long) = withContext(Dispatchers.IO) {
        mutex.withLock {
            backgroundReleaseJob?.cancel()
            backgroundReleaseJob = null
            runLocalImageLifecycleCleanup { maybeReleaseExpiredLocked(nowElapsedMs) }
            appInForeground = true
            backgroundedAtElapsedMs = null
        }
    }

    override suspend fun notifyAppBackgrounded(nowElapsedMs: Long) = withContext(Dispatchers.IO) {
        mutex.withLock {
            appInForeground = false
            backgroundedAtElapsedMs = nowElapsedMs
            scheduleBackgroundReleaseLocked()
        }
    }

    override suspend fun notifyLowMemory() = withContext(Dispatchers.IO) {
        mutex.withLock {
            runLocalImageLifecycleCleanup { closeLocked("low-memory", {}) }
            Unit
        }
    }

    suspend fun reset(
        reason: String,
        trace: (String) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            closeLocked(reason, trace)
        }
    }

    private fun scheduleBackgroundReleaseLocked() {
        backgroundReleaseJob?.cancel()
        backgroundReleaseJob = lifecycleScope.launch {
            delay(NPU_RESIDENT_BACKGROUND_TIMEOUT_MS)
            mutex.withLock {
                runLocalImageLifecycleCleanup { maybeReleaseExpiredLocked(SystemClock.elapsedRealtime()) }
            }
        }
    }

    private fun maybeReleaseExpiredLocked(
        nowElapsedMs: Long,
        trace: (String) -> Unit = {},
    ) {
        val state = NpuResidentLifecycleState(
            appInForeground = appInForeground,
            backgroundedAtElapsedMs = backgroundedAtElapsedMs,
            lastUsedAtElapsedMs = lastUsedAtElapsedMs,
        )
        when {
            isNpuBackgroundReleaseDue(state, nowElapsedMs) -> closeLocked("background-timeout", trace)
            isNpuIdleReleaseDue(state, nowElapsedMs) -> closeLocked("idle-timeout", trace)
        }
    }

    private fun closeConversationLocked(
        reason: String,
        trace: (String) -> Unit,
    ) {
        unsafeReleaseFailure?.let { throw it }
        val activeConversation = conversation
        if (activeConversation != null) {
            try {
                activeConversation.close()
            } catch (failure: Throwable) {
                val releaseFailure = LocalImageReleaseException("conversation", failure)
                unsafeReleaseFailure = releaseFailure
                localImageRunCoordinator.quarantine("npu-conversation-close", listOfNotNull(activeConversation, engine))
                runCatching { trace("$ROUTE_ID conversation_closed=false reason=$reason") }
                throw releaseFailure
            }
        }
        conversation = null
        conversationChatId = null
        conversationInstruction = null
        if (activeConversation != null) runCatching { trace("$ROUTE_ID conversation_closed=true reason=$reason") }
    }

    private fun closeLocked(
        reason: String,
        trace: (String) -> Unit,
    ) {
        closeConversationLocked(reason, trace)
        val activeEngine = engine
        LocalLiteRtContexts.untrack(activeEngine)
        engine = null
        engineModelPath = null
        engineVisionEnabled = false
        engineAudioEnabled = false
        lastUsedAtElapsedMs = null
        backgroundReleaseJob?.cancel()
        backgroundReleaseJob = null
        if (activeEngine != null) {
            try {
                activeEngine.close()
            } catch (failure: Throwable) {
                val releaseFailure = LocalImageReleaseException("engine", failure)
                unsafeReleaseFailure = releaseFailure
                localImageRunCoordinator.quarantine("npu-engine-close", listOf(activeEngine))
                runCatching { trace("$ROUTE_ID engine_closed=false reason=$reason") }
                throw releaseFailure
            }
        }
        engine = null
        engineModelPath = null
        engineVisionEnabled = false
        lastUsedAtElapsedMs = null
        if (activeEngine != null) runCatching { trace("$ROUTE_ID engine_closed=true reason=$reason") }
    }

    private fun writeGenerationTelemetry(
        context: Context,
        modelFile: File,
        prompt: String,
        response: String,
        durationMs: Long,
        nativeChunkCount: Int,
        visibleChunkCount: Int,
        nativeTtftMs: Long?,
        visibleTtftMs: Long?,
        imageInputCount: Int,
        visionBackend: String,
        audioInputCount: Int,
        audioBackend: String,
        maxNumTokens: Int?,
    ) {
        runCatching {
            val promptTokens = NpuStandardRouteS1Contract.estimateOutputTokensFromText(prompt)
            val outputTokens = NpuStandardRouteS1Contract.estimateOutputTokensFromText(response)
            val codeFenceCount = Regex("```", RegexOption.LITERAL).findAll(response).count()
            context.filesDir.resolve(GENERATION_TELEMETRY_FILE_NAME).writeText(
                listOf(
                    "timestamp_ms=${System.currentTimeMillis()}",
                    "route_id=$ROUTE_ID",
                    "model_name=${modelFile.name}",
                    "image_input_count=$imageInputCount",
                    "vision_backend=$visionBackend",
                    "audio_input_count=$audioInputCount",
                    "audio_backend=$audioBackend",
                    "language_backend=NPU",
                    "engine_max_num_tokens=${maxNumTokens?.toString() ?: "model_default"}",
                    "input_token_estimate_code_points=${promptTokens ?: -1}",
                    "output_token_estimate_code_points=${outputTokens ?: -1}",
                    "response_code_points=${response.codePointCount(0, response.length)}",
                    "native_streaming_chunk_count=$nativeChunkCount",
                    "visible_streaming_update_count=$visibleChunkCount",
                    "native_ttft_ms=${nativeTtftMs ?: -1}",
                    "visible_ttft_ms=${visibleTtftMs ?: -1}",
                    "generation_duration_ms=$durationMs",
                    "code_fence_count=$codeFenceCount",
                    "code_fence_completed=${codeFenceCount > 0 && codeFenceCount % 2 == 0}",
                    "response_ends_with_code_fence=${response.trimEnd().endsWith("```")}",
                    "response_length_utf16=${response.length}",
                ).joinToString("\n") + "\n",
            )
        }
    }

    private fun renderStreamingMessageChunk(message: Message): String? =
        message.contents.contents.joinToString(separator = "") { content ->
            when (content) {
                is Content.Text -> content.text
                else -> ""
            }
        }.takeIf { it.isNotEmpty() }

    private fun renderMessage(message: Message): String {
        val text = message.contents.contents.joinToString(separator = "") { content ->
            when (content) {
                is Content.Text -> content.text
                else -> ""
            }
        }
        return text.takeIf { it.isNotBlank() }
            ?: message.contents.toString().takeIf { it.isNotBlank() }
            ?: message.toString()
    }

}

internal fun normalizeNpuConversationStreamingChunk(
    accumulatedText: String,
    callbackText: String,
): String {
    if (callbackText.isEmpty() || accumulatedText.isEmpty()) return callbackText
    return when {
        callbackText == accumulatedText -> ""
        callbackText.startsWith(accumulatedText) -> callbackText.substring(accumulatedText.length)
        else -> callbackText
    }
}
