package io.github.ninbyo02.lami.tts

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.geniex.hasAndroidOpenClLibrary
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val QWEN_LAMI_VOICE_MODEL_ID = "qwen3-lami-cute"
internal const val QWEN_LAMI_GPU_VOICE_MODEL_ID = "qwen3-lami-cute-gpu"
internal const val QWEN_LAMI_REALTIME_VOICE_MODEL_ID = "qwen3-lami-cute-realtime"

internal interface LamiQwenRealtimeDiagnostics {
    /** Enable collection before synthesis. Reading a snapshot does not enable collection. */
    fun setAttemptDiagnosticsEnabled(enabled: Boolean)

    fun realtimeDiagnostics(includeAttempt: Boolean = false): JSONObject
}

/** One explicit debug opt-in controls early PCM and first-segment delivery. */
internal fun qwenEarlyPcmEnabled(): Boolean =
    BuildConfig.DEBUG && Log.isLoggable("LamiQwenEarlyPcm", Log.DEBUG)

internal enum class LamiQwenWaveformPolicy(val segmentsPerGroup: Int) {
    PAIRED(2),
    PER_SEGMENT(1),
}

internal fun qwenAuditionModels(
    context: Context,
    allowStatefulWaveform: Boolean = true,
    waveformPolicy: LamiQwenWaveformPolicy = LamiQwenWaveformPolicy.PAIRED,
    liveLaneDelivery: Boolean = false,
    normalChatPlayback: Boolean = false,
): List<VoiceAuditionModel> {
    val models = context.filesDir.canonicalFile.resolve("local_models")
    val qwenModels = models.resolve("tts_audition/qwen3")
    val managed = qwenModels.resolve("lami-cute")
    val legacy = models.resolve("lami_tts/prepared_hai")
    val directory = if (managed.exists() || !legacy.exists()) managed else legacy
    val gpuDirectory = qwenModels.resolve(LamiQwenGpuBundle.DIRECTORY_NAME)
    val realtimeDirectory = qwenModels.resolve(LamiQwenRealtimeAssets.DIRECTORY_NAME)
    val reason = when {
        !directory.isDirectory -> "Qwen3-TTS の LAMI 参照モデルを配置してください"
        else -> {
            val bundleError = runCatching { LamiQwenBundleContract.read(directory) }.exceptionOrNull()
            when {
                bundleError != null -> bundleError.message ?: "Qwen3-TTS のモデルを読み込めません"
                !qwenMatrixAvailable() -> "この端末で Qwen3-TTS の実行ライブラリを読み込めません"
                else -> null
            }
        }
    }
    val gpuReason = when {
        !Process.is64Bit() || !Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a") ||
            !Build.SOC_MODEL.equals("SM8750", ignoreCase = true) -> "SM8750 搭載端末で利用できます"
        !hasAndroidOpenClLibrary(context) -> "この端末では OpenCL を利用できません"
        reason != null -> reason
        else -> runCatching { LamiQwenGpuBundle.read(gpuDirectory) }.exceptionOrNull()?.message
    }
    val realtimeReason = reason ?: runCatching {
        LamiQwenRealtimeAssets.read(directory, realtimeDirectory)
        check(LamiQwenAdaptiveTalker.isAvailable() && LamiQwenRealtimePredictorStage.isAvailable()) {
            "Qwen3-TTS 高速版の実行ライブラリーが含まれていません"
        }
    }.exceptionOrNull()?.message
    return listOf(
        VoiceAuditionModel(
            id = QWEN_LAMI_REALTIME_VOICE_MODEL_ID,
            label = "Qwen3-TTS LAMI（高速）",
            detail = "端末内 · 逐次音声出力",
            unavailableReason = realtimeReason,
            open = {
                check(realtimeReason == null) { checkNotNull(realtimeReason) }
                LamiQwenAuditionSession(directory, cacheDir = context.cacheDir,
                    realtimeDirectory = realtimeDirectory, normalChatPlayback = normalChatPlayback)
            },
        ),
        VoiceAuditionModel(
            id = QWEN_LAMI_VOICE_MODEL_ID,
            label = "LAMI かわいい声（Qwen3-TTS）",
            detail = "端末内 CPU · ExecuTorch · 短い区間ごとに合成",
            unavailableReason = reason,
            open = {
                check(reason == null) { checkNotNull(reason) }
                LamiQwenAuditionSession(directory)
            },
        ),
        VoiceAuditionModel(
            id = QWEN_LAMI_GPU_VOICE_MODEL_ID,
            label = "LAMI かわいい声（Qwen3-TTS GPU 最適化版）",
            detail = "端末内 · Talker は GPU · 波形は長さに応じて GPU または CPU",
            unavailableReason = gpuReason,
            open = {
                check(gpuReason == null) { checkNotNull(gpuReason) }
                LamiQwenAuditionSession(
                    directory, gpuDirectory, allowStatefulWaveform, waveformPolicy, context.cacheDir, liveLaneDelivery,
                    normalChatPlayback = normalChatPlayback,
                )
            },
        ),
    )
}

private fun qwenMatrixAvailable(): Boolean = try {
    LamiVoiceMatrixKernels
    true
} catch (_: LinkageError) {
    false
}

private class LamiQwenAuditionSession(
    private val directory: File,
    private val gpuDirectory: File? = null,
    private val allowStatefulWaveform: Boolean = false,
    private val waveformPolicy: LamiQwenWaveformPolicy = LamiQwenWaveformPolicy.PAIRED,
    private val cacheDir: File? = null,
    private val liveLaneDelivery: Boolean = false,
    private val normalChatPlayback: Boolean = false,
    private val realtimeDirectory: File? = null,
) : LamiResidentPcmSession, LamiQwenRealtimeDiagnostics {
    private val mutex = Mutex()
    private val cancellation = AtomicLong()
    private val attemptDiagnostics = if (realtimeDirectory != null) LamiQwenAttemptDiagnostics() else null
    @Volatile private var runtime: LamiQwenAuditionRuntime? = null
    private var closed = false
    private val earlyPcmEnabled: Boolean get() = realtimeDirectory != null || qwenEarlyPcmEnabled()

    override fun setAttemptDiagnosticsEnabled(enabled: Boolean) {
        attemptDiagnostics?.setEnabled(enabled)
    }

    override fun realtimeDiagnostics(includeAttempt: Boolean): JSONObject = runtime?.realtimeDiagnostics(includeAttempt)
        ?: JSONObject().put("backend", "not_loaded")

    override val canReuseAfterCancellation: Boolean get() = runtime?.hasPreparedStatefulWaveform == true

    override suspend fun prewarm() = runSession { runtime, checkActive ->
        runtime.prewarmWaveform(checkActive)
        checkActive()
    }

    override suspend fun synthesize(text: String): FloatArray = runSession { runtime, checkActive ->
        val chunks = runtime.split(text).filter(String::isNotBlank).map { runtime.synthesize(it, checkActive) }
        val length = chunks.sumOf { it.size }
        require(length in 1..LamiPcmContract.SAMPLE_RATE * 30) { "生成した音声の長さが範囲外です" }
        val output = FloatArray(length)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(output, offset)
            offset += chunk.size
        }
        output
    }

    override suspend fun stream(text: String, emit: suspend (FloatArray) -> Unit) =
        streamText(text, normalChatPlayback, emit)

    private suspend fun streamText(text: String, openingPair: Boolean, emit: suspend (FloatArray) -> Unit) =
        runSession<Unit> { runtime, checkActive ->
            val trace = currentCoroutineContext()[LiveConversationTtsTrace]
            val chunks = runtime.split(text).filter(String::isNotBlank)
            trace?.mark("qwen_waveform_prepare_start")
            val stateful = runtime.prepareWaveformForPlayback(checkActive)
            trace?.mark(if (stateful) "qwen_waveform_stateful" else "qwen_waveform_full")
            Log.i("LamiQwenTts", "Synthesis started; text_chunks=${chunks.size} stateful=$stateful")
            if (!stateful && !runtime.usesRealtime) {
                for (chunk in chunks) emit(runtime.synthesize(chunk, checkActive))
            } else if (runtime.supportsCodecPipeline) {
                runtime.streamPipelinedSynthesis(chunks.asFlow(), checkActive, emit)
            } else {
                // Prepare adjacent pieces together so their boundary does not wait for synthesis,
                // while bounding the work that a long response can queue ahead of playback.
                for ((index, group) in chunks.chunked(if (earlyPcmEnabled) 1 else waveformPolicy.segmentsPerGroup).withIndex()) {
                    if (group.size == 2 && runtime.tryStreamPairedSynthesis(group, checkActive, emit)) continue
                    if (index == 0 && openingPair && group.size == 2 && !debugMode(LamiQwenAuditionRuntime.PAIR_TAG)) {
                        streamQwenOpeningPair(
                            group[0], group[1], checkActive,
                            stream = { segment, allowPartialPlayback, playbackLeadSamples, receive ->
                                runtime.streamSynthesis(
                                    segment, checkActive, allowPartialPlayback, playbackLeadSamples, receive,
                                )
                            },
                            emit = {
                                trace?.mark("qwen_opening_pair_playback")
                                emit(it)
                            },
                        )
                        continue
                    }
                    val prepared = if (group.size == 2) mutableListOf<FloatArray>() else null
                    for (chunk in group) {
                        checkActive()
                        runtime.streamSynthesis(chunk, checkActive, allowPartialPlayback = prepared == null) { samples ->
                            if (prepared == null) emit(samples) else prepared.add(samples)
                        }
                    }
                    prepared?.forEach {
                        checkActive()
                        emit(it)
                    }
                }
            }
        }

    override suspend fun streamReply(phrases: Flow<String>, emit: suspend (FloatArray) -> Unit) {
        if (gpuDirectory == null && realtimeDirectory == null) {
            super.streamReply(phrases, emit)
            return
        }
        val earlyPcm = earlyPcmEnabled
        // Early PCM uses the serial producer/decoder coordinator, not paired lanes.
        val releaseEachLane = !earlyPcm && (liveLaneDelivery || debugMode(LamiQwenAuditionRuntime.LANE_DELIVERY_TAG))
        val overlap = !earlyPcm && (releaseEachLane || debugMode(LamiQwenAuditionRuntime.OVERLAP_TAG))
        if (!earlyPcm && !overlap && !debugMode("LamiQwenFirstSegment")) {
            if (normalChatPlayback) {
                var openingPhrase = true
                phrases.collect { phrase ->
                    if (phrase.isNotBlank()) {
                        streamText(phrase, openingPhrase, emit)
                        openingPhrase = false
                    }
                }
            } else {
                super.streamReply(phrases, emit)
            }
            return
        }
        if (currentCoroutineContext()[LocalSpeechPlayback] != null) {
            // The reply player checkpoints one input at a time. Keep native codec/waveform
            // pipelining inside each input so its PCM is complete when collect returns.
            var openingPhrase = normalChatPlayback
            phrases.collect { phrase ->
                if (phrase.isNotBlank()) {
                    streamText(phrase, openingPhrase, emit)
                    openingPhrase = false
                }
            }
            return
        }
        runSession { runtime, checkActive ->
            if (runtime.supportsCodecPipeline) {
                runtime.streamPipelinedSynthesis(flow {
                    phrases.collect { phrase ->
                        for (chunk in runtime.split(phrase)) {
                            if (chunk.isNotBlank()) emit(chunk)
                        }
                    }
                }, checkActive, emit)
                return@runSession
            }
            coroutineScope {
                val pending = Channel<String>(capacity = 2)
                launch {
                    try {
                        phrases.collect { phrase ->
                            for (chunk in runtime.split(phrase)) {
                                if (chunk.isNotBlank()) pending.send(chunk)
                            }
                        }
                    } finally {
                        pending.close()
                    }
                }
                suspend fun streamOne(chunk: String) {
                    checkActive()
                    runtime.streamSynthesis(chunk, checkActive, allowPartialPlayback = true, emit = emit)
                }

                val first = pending.receiveCatching().getOrNull() ?: return@coroutineScope
                streamOne(first)
                for (chunk in pending) {
                    // Start immediately when a following phrase has yet to arrive from the conversation.
                    val following = if (overlap && runtime.supportsStageOverlap && runtime.hasPreparedStatefulWaveform) {
                        pending.tryReceive().getOrNull()
                    } else null
                    if (following != null &&
                        runtime.tryStreamOverlappedSynthesis(listOf(chunk, following), checkActive, releaseEachLane, emit)
                    ) continue
                    streamOne(chunk)
                    if (following != null) streamOne(following)
                }
            }
        }
    }

    private fun debugMode(tag: String): Boolean = BuildConfig.DEBUG && Log.isLoggable(tag, Log.DEBUG)

    override fun cancel() {
        cancellation.incrementAndGet()
        attemptDiagnostics?.setEnabled(false)
    }

    override suspend fun close() {
        attemptDiagnostics?.close()
        cancel()
        withContext(Dispatchers.IO) {
            mutex.withLock {
                closed = true
                runtime?.close()
                runtime = null
            }
        }
    }

    private suspend fun <T> runSession(
        work: suspend (LamiQwenAuditionRuntime, suspend () -> Unit) -> T,
    ): T {
        val generation = cancellation.get()
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                check(!closed) { "Qwen3-TTS の試聴を終了しました" }
                val checkActive: suspend () -> Unit = {
                    currentCoroutineContext().ensureActive()
                    if (cancellation.get() != generation) throw CancellationException("Qwen3-TTS audition cancelled")
                }
                checkActive()
                val active = runtime ?: run {
                    val trace = currentCoroutineContext()[LiveConversationTtsTrace]
                    trace?.mark("qwen_runtime_load_start")
                    openRuntime(checkActive).also {
                        runtime = it
                        trace?.mark("qwen_runtime_load_end")
                    }
                }
                work(active, checkActive)
            }
        }
    }

    private suspend fun openRuntime(checkActive: suspend () -> Unit): LamiQwenAuditionRuntime {
        realtimeDirectory?.let { realtime ->
            return LamiQwenAuditionRuntime.open(
                directory = directory, openTalker = null, openPredictor = null,
                loadWaveformDecoder = false, optimizePredictor = true,
                realtimeAssets = LamiQwenRealtimeAssets.read(directory, realtime),
                attemptDiagnostics = attemptDiagnostics, checkActive = checkActive,
            )
        }
        if (gpuDirectory == null) return LamiQwenAuditionRuntime.open(directory, checkActive)
        return LamiQwenAuditionRuntime.open(
            directory = directory,
            openTalker = null,
            openPredictor = null,
            loadWaveformDecoder = false,
            gpuBundle = LamiQwenGpuBundle.read(gpuDirectory, cacheDir),
            preferBf16Predictor = true,
            manageWaveformResidency = true,
            allowStatefulWaveform = allowStatefulWaveform,
            checkActive = checkActive,
        )
    }
}

/** Start the first segment once the second can finish supplying its PCM during playback. */
internal suspend fun streamQwenOpeningPair(
    first: String,
    second: String,
    checkActive: suspend () -> Unit,
    stream: suspend (String, Boolean, Int, suspend (FloatArray) -> Unit) -> Unit,
    emit: suspend (FloatArray) -> Unit,
) {
    val leading = mutableListOf<FloatArray>()
    checkActive()
    stream(first, false, 0) { samples ->
        checkActive()
        if (samples.isNotEmpty()) leading += samples
    }
    check(leading.isNotEmpty()) { "Qwen3-TTS did not render the first segment" }

    checkActive()
    var secondReady = false
    // This audio is still held here, so its entire duration can cover the second decoder.
    stream(second, true, leading.sumOf { it.size }) { samples ->
        checkActive()
        if (samples.isNotEmpty()) {
            if (!secondReady) {
                secondReady = true
                for (buffered in leading) {
                    checkActive()
                    emit(buffered)
                }
                leading.clear()
            }
            checkActive()
            emit(samples)
        }
    }
    check(secondReady) { "Qwen3-TTS did not render the second segment" }
}
