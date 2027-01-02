package io.github.ninbyo02.lami.geniex

import android.app.ActivityManager
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.RemoteException
import android.util.Log
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.ChatTemplateGrammar
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.ProfilingData
import com.geniex.sdk.bean.SamplerConfig
import com.geniex.sdk.bean.VlmChatMessage
import com.geniex.sdk.bean.VlmContent
import com.geniex.sdk.bean.VlmCreateInput
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Bound only by LAMI. Native faults here leave the chat process running. */
class GenieXService : Service() {
    private data class ModelFile(val file: File, val bytes: Long = file.length(), val modified: Long = file.lastModified())
    private data class ResidentKey(val ownerId: Long, val model: ModelFile, val projector: ModelFile?, val target: ComputeTarget)
    private data class PrepareRequest(val ownerId: Long, val modelPath: String, val projectorPath: String, val target: ComputeTarget)
    private data class Preparation(val request: PrepareRequest, val job: Job)
    private data class ResidentSession(
        val serviceToken: Any,
        val key: ResidentKey,
        val session: Closeable,
        val requestId: Long,
        val needsReset: Boolean,
    )
    private class GpuTextBackendFailure(cause: Throwable) : Exception(cause.localizedMessage, cause)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val serviceToken = Any()
    private var activeId: Long? = null
    private var activeResidentOwner = 0L
    private var activeResidentText = false
    private var generation: Job? = null
    private var preparation: Preparation? = null

    @Volatile
    private var loadedModelPath: String? = null

    private val binder = object : IGenieXService.Stub() {
        override fun getLoadedContextTokens(modelPath: String): Int {
            val canonicalPath = runCatching { File(modelPath).canonicalPath }.getOrNull()
            return if (canonicalPath != null && loadedModelPath == canonicalPath) GENIEX_CONTEXT_TOKENS else 0
        }

        override fun generate(
            requestId: Long,
            modelPath: String,
            projectorPath: String,
            compute: String,
            history: String,
            residentOwnerId: Long,
            maxOutputTokens: Int,
            callback: IGenieXCallback,
        ) {
            if (history.length > GenieXRequestLimits.MAX_JSON_CHARS) {
                notifyFailure(callback, GenieXRequestLimits.JSON_SIZE_ERROR)
                return
            }
            logGenieXTiming(requestId, "geniex_service_accepted")
            val gpuText = compute == ComputeTarget.GPU.value && projectorPath.isEmpty() && isGenieXGpuTextModel(modelPath)
            val matchingPreparation = if (residentOwnerId == 0L) null else when {
                gpuText -> PrepareRequest(residentOwnerId, modelPath, projectorPath, ComputeTarget.GPU)
                compute == ComputeTarget.NPU.value -> PrepareRequest(residentOwnerId, modelPath, projectorPath, ComputeTarget.NPU)
                else -> null
            }
            // A discarded live reply may still be unwinding the NPU stream when the corrected request arrives.
            val waitForStoppedRequest = gpuText || compute == ComputeTarget.NPU.value
            startRequest(requestId, compute, callback, residentOwnerId, matchingPreparation, waitForStoppedRequest) {
                runInference(requestId, modelPath, projectorPath, compute, history, residentOwnerId, maxOutputTokens, callback)
            }
        }

        override fun probeToolCalling(requestId: Long, modelPath: String, compute: String, callback: IGenieXCallback) =
            startRequest(requestId, compute, callback) {
                closeResident()
                val model = requireModel(modelPath, compute)
                initializeSdk()
                var engine: LlmWrapper? = null
                var primaryFailure: Throwable? = null
                try {
                    withContext(NonCancellable) {
                        engine = openLlm(model, compute, modelConfig(model, ComputeTarget.entries.single { it.value == compute }))
                    }
                    currentCoroutineContext().ensureActive()
                    GenieXReply(probeGenieXToolCalling(requireNotNull(engine)).name)
                } catch (failure: Throwable) {
                    primaryFailure = failure
                    throw failure
                } finally {
                    engine?.let { closeGenieXSession(it, primaryFailure, { engine = null }, ::reportSessionCloseFailure) }
                }
            }

        override fun cancel(requestId: Long) {
            scope.launch {
                if (activeId == requestId) {
                    cancelPreparation(activeResidentOwner)
                    generation?.cancel()
                }
            }
        }

        override fun releaseResident(ownerId: Long) {
            scope.launch {
                if (activeResidentOwner == ownerId && activeResidentText) {
                    // Preserve matching preparation and the submitted reply when chat is
                    // backgrounded. Its independent request binding owns the remaining work.
                    generation?.join()
                } else {
                    cancelPreparation(ownerId)
                    if (activeResidentOwner == ownerId) generation?.cancel()
                }
                releaseIdleResident(ownerId)
            }
        }

        override fun prepareResident(ownerId: Long, modelPath: String, projectorPath: String, compute: String) {
            val target = when {
                compute == ComputeTarget.NPU.value -> ComputeTarget.NPU
                compute == ComputeTarget.GPU.value && projectorPath.isEmpty() && isGenieXGpuTextModel(modelPath) -> ComputeTarget.GPU
                else -> return
            }
            val request = PrepareRequest(ownerId, modelPath, projectorPath, target)
            scope.launch {
                if (ownerId == 0L || generation?.isCompleted == false || preparation?.request == request) return@launch
                cancelPreparation()
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        withContext(Dispatchers.IO) { nativeMutex.withLock { prepareSession(request) } }
                    } catch (cancelled: CancellationException) {
                        logGenieXTiming(request.ownerId, "geniex_session_prepare_cancelled")
                        throw cancelled
                    } catch (failure: Exception) {
                        logGenieXTiming(request.ownerId, "geniex_session_prepare_failed")
                        Log.w(TAG, "GenieX model preparation failed: type=${failure.javaClass.simpleName}")
                    } catch (failure: LinkageError) {
                        logGenieXTiming(request.ownerId, "geniex_session_prepare_failed")
                        Log.w(TAG, "GenieX model preparation could not load native libraries: type=${failure.javaClass.simpleName}")
                    } finally {
                        if (preparation?.request === request) preparation = null
                    }
                }
                preparation = Preparation(request, job)
                job.start()
            }
        }
    }

    private fun startRequest(
        requestId: Long,
        compute: String,
        callback: IGenieXCallback,
        residentOwnerId: Long = 0L,
        matchingPreparation: PrepareRequest? = null,
        waitForStoppedRequest: Boolean = false,
        run: suspend () -> GenieXReply,
    ) {
        scope.launch {
            val previous = generation?.takeUnless(Job::isCompleted)
            if (previous != null && (!waitForStoppedRequest || !previous.isCancelled)) {
                notifyFailure(callback, "前回の GenieX 推論を終了しています")
                return@launch
            }
            val textRequest = matchingPreparation?.projectorPath == ""
            val preparing = preparation?.takeIf { it.request == matchingPreparation }
            if (preparing == null) cancelPreparation()
            activeId = requestId
            activeResidentOwner = residentOwnerId
            activeResidentText = textRequest
            generation = scope.launch {
                var delivered = false
                var cancelled = false
                var failureMessage: String? = null
                var gpuTextBackendFailed = false
                var primaryFailure: Throwable? = null
                try {
                    // A resend just after Stop must wait for the cancelled JNI stream to join.
                    if (previous != null) withContext(NonCancellable) { previous.join() }
                    preparing?.job?.join()
                    val answer = withContext(Dispatchers.IO) { nativeMutex.withLock { run() } }
                    callback.onFinished(answer.text, answer.completion?.finishReason.orEmpty(),
                        answer.completion?.inputTokens ?: -1L, answer.completion?.outputTokens ?: -1L,
                        answer.completion?.decodeDurationNs ?: -1L)
                    delivered = true
                } catch (stopped: CancellationException) {
                    primaryFailure = stopped
                    cancelled = true
                    throw stopped
                } catch (failure: Exception) {
                    primaryFailure = failure
                    Log.e(TAG, "GenieX inference failed on $compute: type=${failure.javaClass.simpleName}")
                    failureMessage = failure.localizedMessage?.take(240) ?: "GenieX 推論に失敗しました"
                    gpuTextBackendFailed = failure is GpuTextBackendFailure
                } catch (failure: LinkageError) {
                    primaryFailure = failure
                    Log.e(TAG, "GenieX native libraries could not load: type=${failure.javaClass.simpleName}")
                    failureMessage = "端末で GenieX の推論ライブラリを読み込めません"
                } finally {
                    try {
                        if (!delivered && residentOwnerId != 0L) {
                            withContext(NonCancellable) {
                                releaseIdleResident(residentOwnerId, preserveText = cancelled && textRequest,
                                    primaryFailure = primaryFailure)
                            }
                        }
                    } finally {
                        if (activeId == requestId) {
                            activeId = null
                            activeResidentOwner = 0L
                            activeResidentText = false
                        }
                    }
                }
                failureMessage?.let { notifyFailure(callback, it, gpuTextBackendFailed) }
            }
        }
    }

    override fun onBind(intent: Intent) = binder

    override fun onUnbind(intent: Intent): Boolean {
        cancelPreparation()
        generation?.cancel()
        return false
    }

    override fun onDestroy() {
        loadedModelPath = null
        cancelPreparation()
        scope.cancel()
        CoroutineScope(Dispatchers.IO).launch { releaseIdleResident() }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            cancelPreparation()
            scope.launch { releaseIdleResident() }
        }
    }

    private fun cancelPreparation(ownerId: Long? = null) {
        val active = preparation ?: return
        if (ownerId != null && active.request.ownerId != ownerId) return
        preparation = null
        active.job.cancel()
    }

    private suspend fun releaseIdleResident(
        ownerId: Long? = null,
        preserveText: Boolean = false,
        primaryFailure: Throwable? = null,
    ) = withContext(Dispatchers.IO) {
        nativeMutex.withLock {
            val resident = residentSession
            if (resident != null && resident.serviceToken === serviceToken && (ownerId == null || resident.key.ownerId == ownerId)) {
                if (preserveText && resident.key.projector == null && resident.session is LlmWrapper) return@withLock
                closeResident(primaryFailure)
            }
        }
    }

    // Call with nativeMutex held and detach before closing, including after native errors.
    private fun closeResident(primaryFailure: Throwable? = null) {
        val resident = residentSession ?: return
        val released = closeGenieXSession(resident.session, primaryFailure, {
            residentSession = null
            loadedModelPath = null
        }, ::reportSessionCloseFailure)
        logGenieXTiming(resident.requestId, if (released) "geniex_session_released" else "geniex_session_release_failed")
    }

    private fun reportSessionCloseFailure(failure: Throwable) {
        Log.w(TAG, "GenieX session release failed: type=${failure.javaClass.simpleName}")
    }

    // The native lock protects both the session and ownership during idle eviction.
    private fun retainResident(key: ResidentKey, session: Closeable, requestId: Long, needsReset: Boolean) {
        val resident = ResidentSession(serviceToken, key, session, requestId, needsReset)
        residentSession = resident
        loadedModelPath = key.model.file.path
        scope.launch {
            val idleTimeout = if (key.projector == null && key.target == ComputeTarget.NPU) TEXT_RESIDENT_IDLE_TIMEOUT_MS
                else RESIDENT_IDLE_TIMEOUT_MS
            delay(idleTimeout)
            withContext(Dispatchers.IO) {
                nativeMutex.withLock {
                    if (residentSession === resident) closeResident()
                }
            }
        }
    }

    private fun notifyFailure(callback: IGenieXCallback, message: String, gpuTextBackendFailed: Boolean = false) {
        try {
            callback.onError(message, gpuTextBackendFailed)
        } catch (disconnected: RemoteException) {
            Log.d(TAG, "Chat disconnected: type=${disconnected.javaClass.simpleName}")
        }
    }

    private fun appFile(path: String, directory: String): File {
        val root = filesDir.resolve(directory).canonicalFile
        val file = File(path).canonicalFile
        require(file.toPath().startsWith(root.toPath()) && file.isFile && file.canRead()) {
            "登録したファイルを読み込めません。ファイルを選び直してください"
        }
        return file
    }

    private suspend fun requireModel(modelPath: String, compute: String): File {
        check(Process.is64Bit() && Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a")) {
            "この端末では GenieX を使用できません"
        }
        val target = ComputeTarget.entries.single { it.value == compute }
        require(target != ComputeTarget.NPU || isSnapdragon()) {
            "GenieX の NPU 推論には対応する Snapdragon 端末が必要です"
        }
        val model = appFile(modelPath, "local_models/geniex")
        GgufModelPolicy.requireUsableModel(model, target)
        return model
    }

    private suspend fun inspectProjector(model: File, projector: File): GgufProjectorCapabilities {
        require(projector.isGenieXProjectorFor(model)) {
            "モデル本体と mmproj の組み合わせが一致しません"
        }
        return requireNotNull(GgufModelPolicy.inspectProjector(projector)) {
            "登録した mmproj を読み込めません。ファイルを選び直してください"
        }.also { GgufModelPolicy.requireCompatibleProjector(model, it) }
    }

    private fun initializeSdk() {
        val sdk = GenieXSdk.getInstance()
        var initError: String? = null
        sdk.init(applicationContext, object : GenieXSdk.InitCallback {
            override fun onSuccess() = Unit
            override fun onFailure(reason: String) { initError = reason }
        })
        check(initError == null) { "GenieX の初期化に失敗しました ($initError)" }
    }

    private fun usesLimitedGpuOffload(model: File, target: ComputeTarget): Boolean =
        target == ComputeTarget.GPU && model.length() >= LARGE_GPU_GGUF_BYTES

    private fun modelConfig(model: File, target: ComputeTarget): ModelConfig {
        // Full OpenCL offload can terminate the process while loading large weights on Android.
        val limitedGpuOffload = usesLimitedGpuOffload(model, target)
        return ModelConfig(
            nCtx = GENIEX_CONTEXT_TOKENS, nThreads = 4, nThreadsBatch = 4, nBatch = 512,
            nUBatch = if (limitedGpuOffload) 64 else 256,
            nGpuLayers = if (limitedGpuOffload) 4 else -1,
        )
    }

    private suspend fun openLlm(model: File, compute: String, config: ModelConfig): LlmWrapper {
        if (compute == ComputeTarget.GPU.value && isGenieXGpuTextModel(model.path)) {
            val memory = ActivityManager.MemoryInfo()
            getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
            check(!memory.lowMemory) { "GenieX のGPUモデルを読み込むためのメモリが不足しています" }
        }
        return LlmWrapper.builder().llmCreateInput(
            LlmCreateInput(model_path = model.path, config = config, runtime_id = "llama_cpp", compute_unit = compute),
        ).build().getOrThrow()
    }

    private fun openVision(model: File, projector: File, target: ComputeTarget): GenieXVlmSession =
        GenieXVlmSession(
            VlmCreateInput(
                model_path = model.path, mmproj_path = projector.path,
                config = modelConfig(model, target), runtime_id = "llama_cpp", compute_unit = target.value,
                // Leave OpenCL memory for the language model when it only partly fits.
                vit_device_id = "CPU".takeIf { usesLimitedGpuOffload(model, target) },
            ),
        )

    // Called with nativeMutex held. A cancellation during open still owns the session until it can be closed.
    private suspend fun prepareSession(request: PrepareRequest) {
        val target = request.target
        val model = requireModel(request.modelPath, target.value)
        val projector = request.projectorPath.takeIf(String::isNotBlank)?.let { appFile(it, "local_models/geniex") }
        if (projector != null) require(inspectProjector(model, projector).supportsImage) { "登録した mmproj は画像入力に対応していません" }
        val key = ResidentKey(request.ownerId, ModelFile(model), projector?.let(::ModelFile), target)
        val retained = residentSession
        if (retained != null && retained.serviceToken === serviceToken && retained.key == key) return
        currentCoroutineContext().ensureActive()
        closeResident()
        logGenieXTiming(request.ownerId, "geniex_session_prepare_start")
        initializeSdk()
        var session: Closeable? = null
        var primaryFailure: Throwable? = null
        try {
            withContext(NonCancellable) {
                session = if (projector == null) openLlm(model, target.value, modelConfig(model, target))
                    else openVision(model, projector, target)
            }
            currentCoroutineContext().ensureActive()
            val opened = checkNotNull(session)
            if (opened is GenieXVlmSession) check(opened.capabilities.supportsVision) { "このモデルと mmproj では画像入力を初期化できません" }
            currentCoroutineContext().ensureActive()
            retainResident(key, opened, request.ownerId, needsReset = false)
            session = null
            logGenieXTiming(request.ownerId, if (projector == null) "geniex_text_session_prepared" else "geniex_session_prepared")
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            session?.let { closeGenieXSession(it, primaryFailure, { session = null }, ::reportSessionCloseFailure) }
        }
    }

    private suspend fun runInference(
        requestId: Long,
        modelPath: String,
        projectorPath: String,
        compute: String,
        history: String,
        residentOwnerId: Long,
        maxOutputTokens: Int,
        callback: IGenieXCallback,
    ): GenieXReply {
        require(maxOutputTokens in 1..GENIEX_CHAT_MAX_OUTPUT_TOKENS)
        logGenieXTiming(requestId, "geniex_service_start")
        val turns = decodeGenieXTurns(history)
        val imagePaths = turns.flatMap { it.orderedImagePaths }
        val audioPaths = turns.mapNotNull { it.audioPath }
        for (path in imagePaths) {
            val file = appFile(path, "chat_attachments")
            require(file.length() in 1L..GenieXRequestLimits.MAX_IMAGE_BYTES) { GenieXRequestLimits.IMAGE_SIZE_ERROR }
        }
        for (path in audioPaths) {
            val file = appFile(path, "chat_attachments")
            require(file.length() in 1L..GenieXRequestLimits.MAX_AUDIO_BYTES.toLong()) { GenieXRequestLimits.AUDIO_SIZE_ERROR }
        }
        val imageCount = imagePaths.size
        val audioCount = audioPaths.size
        val model = requireModel(modelPath, compute)
        val target = ComputeTarget.entries.single { it.value == compute }
        val hasMedia = imageCount > 0 || audioCount > 0
        val projector = projectorPath.takeIf { hasMedia && it.isNotBlank() }
            ?.let { appFile(it, "local_models/geniex") }
        val capabilities = projector?.let { inspectProjector(model, it) }
        require(imageCount == 0 || capabilities?.supportsImage == true) { "登録した mmproj は画像入力に対応していません" }
        require(audioCount == 0 || capabilities?.supportsAudio == true) { "登録した mmproj は音声入力に対応していません" }
        val gpuText = target == ComputeTarget.GPU && !hasMedia && isGenieXGpuTextModel(model.path)
        val npuResident = target == ComputeTarget.NPU && (!hasMedia || projector != null && imageCount > 0 && audioCount == 0)
        val residentKey = if (residentOwnerId != 0L && (gpuText || npuResident)) {
            ResidentKey(residentOwnerId, ModelFile(model), projector?.let(::ModelFile), target)
        } else null
        currentCoroutineContext().ensureActive()
        logGenieXTiming(requestId, "geniex_inputs_ready")

        val requestContext = currentCoroutineContext()
        var wrapper: Closeable? = null
        var primaryFailure: Throwable? = null
        var canRetainSession = true
        try {
            initializeSdk()
            logGenieXTiming(requestId, "geniex_sdk_ready")
            // Keep ownership even if the caller stops during native model creation.
            withContext(NonCancellable) {
                val retained = residentSession
                if (retained != null && retained.serviceToken === serviceToken && retained.key == residentKey) {
                    residentSession = null
                    wrapper = retained.session
                    if (!retained.needsReset) {
                        logGenieXTiming(requestId, "geniex_session_prepared_used")
                    } else {
                        logGenieXTiming(requestId, "geniex_session_reset_start")
                        val failure = runCatching {
                            when (val session = retained.session) {
                                is LlmWrapper -> check(session.reset() == 0) { "GenieX text reset failed" }
                                is GenieXVlmSession -> session.reset()
                                else -> error("Unknown resident GenieX session")
                            }
                        }.exceptionOrNull()
                        if (failure == null) {
                            logGenieXTiming(requestId, "geniex_session_reused")
                        } else {
                            if (failure is CancellationException || (failure !is RuntimeException && failure !is LinkageError)) {
                                throw failure
                            }
                            closeGenieXSession(retained.session, failure, {
                                wrapper = null
                                loadedModelPath = null
                            }, ::reportSessionCloseFailure)
                            logGenieXTiming(requestId, "geniex_session_reset_failed")
                        }
                    }
                }
                if (wrapper == null) {
                    requestContext.ensureActive()
                    closeResident()
                    logGenieXTiming(requestId, "geniex_session_open_start")
                    wrapper = if (projector == null) {
                        openLlm(model, compute, modelConfig(model, target))
                    } else {
                        openVision(model, projector, target)
                    }
                    logGenieXTiming(requestId, "geniex_session_open_end")
                }
                loadedModelPath = model.path
            }
            currentCoroutineContext().ensureActive()
            val output = StringBuilder()
            val outputBudget = GenieXOutputBudget()
            val maxTokens = maxOutputTokens
            var firstToken = true
            val emit: suspend (String) -> Unit = { text ->
                currentCoroutineContext().ensureActive()
                outputBudget.recordChunk(text)
                if (firstToken) {
                    firstToken = false
                    logGenieXTiming(requestId, "geniex_first_token")
                }
                output.append(text)
                callback.onToken(text)
            }
            val completion = when (val engine = checkNotNull(wrapper)) {
                is LlmWrapper -> {
                    val template = engine.applyChatTemplate(
                        turns.map { ChatMessage(role = it.role, content = it.text) }.toTypedArray(), null, false,
                    ).getOrThrow()
                    logGenieXTiming(requestId, "geniex_prompt_ready")
                    // SDK tokenization, prefill and the first decode are inside this interval.
                    logGenieXTiming(requestId, "geniex_stream_start")
                    suspend fun generate(prompt: String, tokenLimit: Int): GenieXCompletion =
                        consumeGenieXStream(
                            stream = engine.generateStreamFlow(prompt, config = generationConfig(tokenLimit, template.chatTemplateGrammar)),
                            maxTokens = tokenLimit,
                            stopStream = { engine.stopStream().getOrThrow() },
                            onToken = emit,
                        ).toCompletion(tokenLimit)

                    generateGenieXText(
                        prompt = template.formattedText,
                        maxTokens = maxTokens,
                        output = output,
                        generate = ::generate,
                        continueGeneration = { prompt, tokenLimit ->
                            logGenieXTiming(requestId, "geniex_generation_continuation")
                            canRetainSession = false
                            try {
                                // Replay the exact prefix with a clean cache. Retokenization can
                                // otherwise roll back a different token at the prompt boundary.
                                check(engine.reset() == 0) { "GenieX text reset failed before continuation" }
                                generate(prompt, tokenLimit).also { canRetainSession = true }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: RuntimeException) {
                                Log.w(TAG, "GenieX continuation failed after a partial reply: type=${failure.javaClass.simpleName}")
                                null
                            }
                        },
                    )
                }
                is GenieXVlmSession -> {
                    if (imageCount > 0 || audioCount > 0) {
                        val actual = engine.capabilities
                        check(imageCount == 0 || actual.supportsVision) { "このモデルと mmproj では画像入力を初期化できません" }
                        check(audioCount == 0 || actual.supportsAudio) { "このモデルと mmproj では音声入力を初期化できません" }
                    }
                    val messages = turns.map { it.toVlmMessage() }.toTypedArray()
                    val template = engine.applyChatTemplate(messages)
                    logGenieXTiming(requestId, "geniex_prompt_ready")
                    logGenieXTiming(requestId, "geniex_media_mapping_start")
                    val config = engine.injectMediaPathsToConfig(messages, generationConfig(maxTokens, template.chatTemplateGrammar))
                    check(config.imagePaths.orEmpty().toList() == imagePaths && config.audioCount == audioCount) {
                        "GenieX が添付ファイルを読み込めませんでした"
                    }
                    logGenieXTiming(requestId, "geniex_media_ready")
                    logGenieXTiming(requestId, "geniex_stream_start")
                    consumeGenieXStream(
                        stream = engine.generateStreamFlow(template.formattedText, config = config),
                        maxTokens = maxTokens,
                        stopStream = { engine.stopStream() },
                        onToken = emit,
                    ).toCompletion(maxTokens)
                }
                else -> error("Unknown GenieX session")
            }
            Log.i(TAG, "Generation finished: reason=${completion.finishReason} input_tokens=${completion.inputTokens} " +
                "output_tokens=${completion.outputTokens} output_limit=$maxTokens")
            logGenieXTiming(requestId, "geniex_generation_done")
            val reply = output.toString().trim()
            check(reply.isNotBlank()) { "GenieX の応答が空でした" }
            currentCoroutineContext().ensureActive()
            val session = wrapper
            if (residentKey != null && session != null && canRetainSession) {
                retainResident(residentKey, session, requestId, needsReset = true)
                wrapper = null
                logGenieXTiming(requestId, "geniex_session_retained")
            }
            return GenieXReply(reply, completion)
        } catch (cancelled: CancellationException) {
            primaryFailure = cancelled
            // consumeGenieXStream requests stop and joins its JNI producer before throwing.
            // Preserve only a stopped text model; reset its context before the next request.
            // Native/stop failures still close the model, as do media requests.
            val session = wrapper
            if (residentKey != null && residentKey.projector == null && session is LlmWrapper && canRetainSession &&
                cancelled.suppressed.isEmpty()) {
                retainResident(residentKey, session, requestId, needsReset = true)
                wrapper = null
                logGenieXTiming(requestId, "geniex_session_cancel_retained")
            }
            throw cancelled
        } catch (failure: Throwable) {
            val routedFailure = if (gpuText && failure !is RemoteException && failure !is GenieXOutputLimitExceeded &&
                (failure is Exception || failure is LinkageError || failure is OutOfMemoryError)
            ) GpuTextBackendFailure(failure) else failure
            primaryFailure = routedFailure
            throw routedFailure
        } finally {
            wrapper?.let { session ->
                closeGenieXSession(session, primaryFailure, {
                    wrapper = null
                    loadedModelPath = null
                }, ::reportSessionCloseFailure)
            }
        }
    }

    private fun GenieXTurn.toVlmMessage() = VlmChatMessage(role = role, contents = buildList {
        // Gemma 4's tested template places the image before text and audio after it.
        orderedImagePaths.forEach { add(VlmContent(type = "image", text = it)) }
        add(VlmContent(type = "text", text = text))
        audioPath?.let { add(VlmContent(type = "audio", text = it)) }
    })

    private fun generationConfig(maxTokens: Int, grammar: ChatTemplateGrammar?) = GenerationConfig(
        maxTokens = maxTokens,
        samplerConfig = SamplerConfig(
            temperature = 0.1f, topK = 50, repetitionPenalty = 1.1f, chatTemplateGrammar = grammar,
        ),
    )

    private fun ProfilingData?.toCompletion(maxTokens: Int): GenieXCompletion =
        genieXCompletion(this?.stopReason, this?.promptTokens, this?.generatedTokens, maxTokens, this?.decodeTimeMs)

    private companion object {
        const val TAG = "LamiGenieX"
        const val LARGE_GPU_GGUF_BYTES = 4L * 1024 * 1024 * 1024
        const val RESIDENT_IDLE_TIMEOUT_MS = 40_000L
        const val TEXT_RESIDENT_IDLE_TIMEOUT_MS = 120_000L
        // A new bind can arrive while the previous service instance closes JNI.
        val nativeMutex = Mutex()
        private var residentSession: ResidentSession? = null
    }
}

internal fun isSnapdragon(): Boolean =
    Build.SOC_MANUFACTURER.equals("Qualcomm", ignoreCase = true) ||
        Build.SOC_MODEL.startsWith("SM", ignoreCase = true)
