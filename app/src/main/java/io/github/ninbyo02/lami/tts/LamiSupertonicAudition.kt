package io.github.ninbyo02.lami.tts

import android.content.Context
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.geniex.genieXNpuActivity
import java.io.File
import java.text.Normalizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val SUPERTONIC_SAMPLE_RATE = 44_100
private const val SUPERTONIC_THREADS = 4
internal const val SUPERTONIC_LIVE_CPU_MAX_CODE_POINTS = 16
private const val DURATION = "duration_predictor.int8.onnx"
private const val TEXT_ENCODER = "text_encoder.int8.onnx"
private const val ESTIMATOR = "vector_estimator.int8.onnx"
private const val VOCODER = "vocoder.int8.onnx"
private const val CONFIG = "tts.json"
private const val INDEXER = "unicode_indexer.bin"
private const val STYLE = "voice.bin"
private const val SARAH_VARIANT = "sarah-f1"
internal const val SUPERTONIC_SARAH_MODEL_ID = "supertonic3-$SARAH_VARIANT"
// The 64-token GPU input includes nine language-tag characters and optional punctuation.
private const val SARAH_GPU_TEXT_LIMIT = 54
// PocketPal uses the reference duration divisor: its 1.0 speed plus 0.05.
private val sarahProsody = SupertonicPhraseProsody(speed = 1.05f, gain = 1f)
private val supertonicFiles = listOf(DURATION, TEXT_ENCODER, ESTIMATOR, VOCODER, CONFIG, INDEXER, STYLE)
private val supertonicVariantId = Regex("[a-z0-9][a-z0-9_-]{0,47}")

private data class SupertonicAuditionProfile(val folder: String, val label: String, val steps: Int)

internal enum class LamiSupertonicNpuPreparation(val nativeMode: Int) {
    NONE(0), OPEN_ONLY(1), WARM_RUN(2),
}

internal fun liveSupertonicNpuPreparation(): LamiSupertonicNpuPreparation = when {
    !BuildConfig.DEBUG || !LamiSupertonicStreamingRuntime.npuPreparationAvailable -> LamiSupertonicNpuPreparation.NONE
    Log.isLoggable("LamiSupertonicWarmRun", Log.DEBUG) -> LamiSupertonicNpuPreparation.WARM_RUN
    Log.isLoggable("LamiSupertonicOpenOnly", Log.DEBUG) -> LamiSupertonicNpuPreparation.OPEN_ONLY
    else -> LamiSupertonicNpuPreparation.NONE
}

internal fun liveSupertonicCpuOpeningEnabled(): Boolean =
    BuildConfig.DEBUG && Log.isLoggable("LamiSupertonicCpuOpen", Log.DEBUG)

internal fun splitSupertonicSarahText(text: String): List<String> {
    val normalized = Normalizer.normalize(text.trim(), Normalizer.Form.NFKD)
    if (normalized.isBlank()) return emptyList()
    if (normalized.codePointCount(0, normalized.length) <= SARAH_GPU_TEXT_LIMIT) return listOf(normalized)
    return VoiceAuditionTextChunks.split(normalized, maxPieceCodePoints = SARAH_GPU_TEXT_LIMIT) { _, _ -> true }
}

internal fun resolveSupertonicChatModel(context: Context, modelId: String): VoiceAuditionModel? {
    val models = supertonicAuditionModels(context, normalChatPlayback = true)
    val selected = models.firstOrNull { it.id == modelId }
    if (modelId == LamiSupertonicGpuBundle.MODEL_ID && (selected == null || selected.unavailableReason != null)) {
        return models.firstOrNull { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
    }
    return selected
}

internal fun supertonicAuditionModels(
    context: Context,
    numThreads: Int? = null,
    vocoderFrames: Int? = null,
    vocoderTailFrames: Int? = null,
    profileStages: Boolean = false,
    npuPreparation: LamiSupertonicNpuPreparation = LamiSupertonicNpuPreparation.NONE,
    normalChatPlayback: Boolean = false,
    preparedPhraseCacheEnabled: Boolean = true,
    speechProsodyOverride: SupertonicPhraseProsody? = null,
    generationStepsOverride: Int? = null,
    useUniDic: Boolean = true,
    generationSeedOverride: Int? = null,
    gpuAccelerationEnabled: Boolean = true,
): List<VoiceAuditionModel> {
    val threads = numThreads ?: if (normalChatPlayback && Build.SOC_MODEL.equals("SM8750", ignoreCase = true)) 6 else SUPERTONIC_THREADS
    require(threads in 1..8)
    require(generationStepsOverride == null || generationStepsOverride in 5..10)
    require(generationSeedOverride == null || generationSeedOverride in listOf(42, 17, 73))
    LamiSupertonicVocoderWindowPolicy.validate(vocoderFrames, vocoderTailFrames)
    check(((vocoderTailFrames ?: 0) == 0 && !profileStages) || LamiSupertonicStreamingRuntime.diagnosticsAvailable) {
        "The Supertonic profiling runtime is required for stage timing and separate tail windows"
    }
    val filesDir = context.applicationContext.filesDir.canonicalFile
    val root = filesDir.resolve("local_models/tts_audition/supertonic3")
    val defaults = listOf(
        SupertonicAuditionProfile("light5", "Supertonic 3 Light5", 5),
        SupertonicAuditionProfile("hq10", "Supertonic 3 HQ10", 10),
    )
    val defaultIds = defaults.mapTo(mutableSetOf()) { it.folder }
    val variants = root.listFiles().orEmpty()
        .filter { it.isDirectory && supertonicVariantId.matches(it.name) && it.name !in defaultIds }
        .sortedBy(File::getName)
        .map {
            val label = if (it.name == SARAH_VARIANT) "Supertonic 3 Sarah（F1）" else "Supertonic 3 (${it.name})"
            SupertonicAuditionProfile(it.name, label, 5)
        }
    val npuNativeDirectory = File(context.applicationInfo.nativeLibraryDir)
    val hasNpuRuntime = Build.SOC_MODEL.equals(LamiSupertonicNpuBundle.SOC, ignoreCase = true) &&
        LamiSupertonicStreamingRuntime.npuAvailable && LamiSupertonicNpuBundle.hasRuntimeLibraries(npuNativeDirectory)
    val installedGpuBundle by lazy {
        if (!LamiSupertonicGpuBundle.supportedDevice()) null
        else runCatching { LamiSupertonicGpuBundle.read(filesDir.resolve(LamiSupertonicGpuBundle.RELATIVE_DIRECTORY)) }
            .onFailure { Log.w("LamiSupertonic", "supertonic_gpu_unavailable reason=${it.message}") }.getOrNull()
    }
    return (defaults + variants).flatMap { profile ->
        val managed = root.resolve(profile.folder)
        val legacy = filesDir.resolve("supertonic3-${profile.folder}")
        val directory = if (managed.exists() || !legacy.isDirectory) managed else legacy
        if (profile.steps != 5 && !directory.isDirectory) return@flatMap emptyList()

        val unavailable = supertonicAvailability(directory, profile.steps)
        val sarah = profile.folder == SARAH_VARIANT
        // Both speakers use the same denoiser and vocoder. The audition directory supplies the style.
        val sarahGpuBundle = if (sarah && unavailable == null) installedGpuBundle else null
        val playback = if (unavailable == null && LamiSupertonicStreamingRuntime.available) {
            "逐次再生"
        } else {
            "文ごとに合成して再生"
        }
        val tailFrames = when {
            vocoderTailFrames != null -> vocoderTailFrames.takeIf { it > 0 }
            vocoderFrames == null && (profile.folder == "light5" || sarahGpuBundle != null) &&
                Build.SOC_MODEL.equals("SM8750", ignoreCase = true) && LamiSupertonicStreamingRuntime.diagnosticsAvailable ->
                LamiSupertonicVocoderWindowPolicy.ADAPTIVE_TAIL_FRAMES
            else -> null
        }
        fun open(npuBundle: LamiSupertonicNpuBundle? = null, gpuBundle: LamiSupertonicGpuBundle? = null) = LamiSupertonicAuditionSession(
            directory, profile.steps, numThreads ?: if (sarahGpuBundle != null) 6 else threads,
            vocoderFrames, tailFrames, profileStages, npuBundle, npuPreparation,
            normalChatPlayback, preparedPhraseCacheEnabled,
            expressiveProsody = profile.folder == "light5",
            speechProsodyOverride = speechProsodyOverride,
            generationStepsOverride = if (profile.folder == "light5") generationStepsOverride else null,
            useUniDic = useUniDic && !sarah,
            generationSeedOverride = if (profile.folder == "light5") generationSeedOverride else null,
            gpuBundle = gpuBundle,
            applicationContext = context.applicationContext,
            gpuAccelerationEnabled = gpuAccelerationEnabled,
            sarah = sarah,
        )
        val model = VoiceAuditionModel(
            id = "supertonic3-${profile.folder}",
            label = profile.label,
            detail = if (sarah) {
                val backend = if (sarahGpuBundle != null) "GPU · FP32" else "CPU"
                val language = if (LamiSupertonicStreamingRuntime.autoLanguageAvailable) "言語自動 · " else ""
                "$backend · 5ステップ · $language$playback"
            } else "CPU · ${if (profile.folder == "light5") "5〜7" else profile.steps.toString()}ステップ · $playback",
            unavailableReason = unavailable,
            open = { open(gpuBundle = sarahGpuBundle) },
            splitText = if (sarah) ::splitSupertonicSarahText else LamiSupertonicJapaneseText::split,
        )
        val choices = mutableListOf(model)
        if (model.id == LamiSupertonicNpuBundle.CPU_MODEL_ID && LamiSupertonicGpuBundle.supportedDevice()) {
            val gpuBundle = installedGpuBundle
            choices += model.copy(
                id = LamiSupertonicGpuBundle.MODEL_ID,
                label = "Supertonic 3 Light5（GPU安定版）",
                detail = "NX733J · FP32 · 逐次再生 · CPUフォールバック",
                unavailableReason = unavailable ?: if (gpuBundle == null) "Light5 GPU用のモデルを配置してください。" else null,
                open = { open(gpuBundle = gpuBundle) },
            )
        }
        if (model.id != LamiSupertonicNpuBundle.CPU_MODEL_ID || !hasNpuRuntime) return@flatMap choices

        val npuDirectory = filesDir.resolve(LamiSupertonicNpuBundle.RELATIVE_DIRECTORY)
        val npuBundle = if (npuDirectory.exists()) {
            try {
                LamiSupertonicNpuBundle.read(npuDirectory, npuNativeDirectory, directory.resolve(ESTIMATOR))
            } catch (failure: Exception) {
                Log.w("LamiSupertonic", "supertonic_npu_unavailable reason=${failure.message}")
                null
            }
        } else null
        choices += model.copy(
            id = LamiSupertonicNpuBundle.MODEL_ID,
            label = "Supertonic 3 Light5（NPU）",
            detail = "ノイズ除去に NPU を使用 · CPU フォールバック · $playback",
            unavailableReason = unavailable ?: if (npuBundle == null) "Supertonic 3 の NPU データを配置してください。" else null,
            open = { open(npuBundle) },
        )
        choices
    }
}

private fun supertonicAvailability(directory: File, steps: Int): String? {
    if (!directory.isDirectory) return "Supertonic 3 のモデルを配置してください。"
    val missing = supertonicFiles.filterNot { name -> directory.resolve(name).let { it.isFile && it.length() > 0 } }
    if (missing.isNotEmpty()) return "不足ファイル ${missing.joinToString()}"
    val metadata = directory.resolve("manifest.json")
    if (metadata.isFile) {
        val compatible = runCatching {
            val manifest = JSONObject(metadata.readText())
            val options = manifest.optJSONObject("recommended_runtime_options")
            val profile = manifest.optJSONObject("profile")
            listOfNotNull(manifest, options, profile).all { values ->
                values.optInt("steps", steps) == steps && values.optInt("sid", 0) == 0
            }
        }.getOrDefault(false)
        if (!compatible) return "Supertonic 3 の話者またはステップ数が選択したモデルと一致しません。"
    }
    if (!LamiSupertonicStreamingRuntime.loaded) return "Supertonic 3 の実行ライブラリを読み込めません。"
    return null
}

/** One worker owns the raw sherpa pointer until the current native call has finished. */
private class LamiSupertonicAuditionSession(
    private val directory: File,
    private val steps: Int,
    private val numThreads: Int,
    private val vocoderFrames: Int?,
    private val vocoderTailFrames: Int?,
    private val profileStages: Boolean,
    private val npuBundle: LamiSupertonicNpuBundle?,
    private val npuPreparation: LamiSupertonicNpuPreparation,
    private val normalChatPlayback: Boolean,
    private val preparedPhraseCacheEnabled: Boolean,
    private val expressiveProsody: Boolean,
    private val speechProsodyOverride: SupertonicPhraseProsody?,
    private val generationStepsOverride: Int?,
    private val useUniDic: Boolean,
    private val generationSeedOverride: Int?,
    private val gpuBundle: LamiSupertonicGpuBundle?,
    private val applicationContext: Context,
    private val gpuAccelerationEnabled: Boolean,
    private val sarah: Boolean,
) : LamiResidentPcmSession, LamiGpuExperimentSession, LiveOpeningPcmSource {
    private val language = if (sarah && LamiSupertonicStreamingRuntime.autoLanguageAvailable) "na" else "ja"
    private fun baselineProsodyForText(text: String): SupertonicPhraseProsody = when {
        sarah -> sarahProsody
        expressiveProsody && speechProsodyOverride != null -> speechProsodyOverride
        else -> LamiSupertonicProsody.forText(text, expressiveProsody)
    }
    private fun prosodyForText(text: String): SupertonicPhraseProsody {
        val baseline = baselineProsodyForText(text)
        return learned(text)?.let { baseline.copy(speed = it.speed ?: baseline.speed, denoiseSteps = it.steps) } ?: baseline
    }
    private fun comparisonProfile(text: String, forceCpu: Boolean): SpeechQualityProfile {
        val original = baselineProsodyForText(text)
        val originalSteps = generationStepsOverride ?: original.denoiseSteps ?: steps
        // If the uncorrected route could use NPU, keep the pair indeterminate until an
        // equivalent NPU replay is supported. Do not silently substitute a CPU baseline.
        return SpeechQualityProfile(baseNativeText(text), originalSteps,
            forceCpu || npuBundle == null && gpuBundle == null ||
                (if (gpuBundle != null) originalSteps !in 5..7 else originalSteps != 5) ||
                (!sarah && LamiSupertonicJapaneseText.prefersCpuDiction(text)),
            original.speed, generationSeedOverride ?: 42)
    }
    private fun learned(text: String): SpeechQualityDecision? {
        if (sarah) return null
        val capture = SpeechQualityCapture.current() ?: return null
        if (capture.snapshot.rules.isEmpty()) return null
        return capture.decision(text, baseNativeText(text))
    }
    private fun nativeText(text: String): String = learned(text)?.nativeText ?: baseNativeText(text)
    private fun baseNativeText(text: String): String {
        if (sarah) return text
        val spoken = if (!useUniDic) text else try {
            LamiSupertonicJapaneseText.nativeInput(text)
        } catch (failure: Exception) {
            Log.w("LamiSupertonic", "supertonic_unidic_fallback", failure)
            text
        }
        return SpeechInlineCode.render(spoken, final = true)
    }
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "LamiSupertonicAudition").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val mutex = Mutex()
    private val generation = AtomicLong()
    private val closed = AtomicBoolean()
    private var engine: OfflineTts? = null
    private var verifiedNpuBundle: LamiSupertonicNpuBundle? = null
    private var verifiedGpuBundle: LamiSupertonicGpuBundle? = null
    @Volatile private var gpuState = if (gpuAccelerationEnabled) 0 else -3
    override val gpuPreparationState: Int get() = gpuState
    // The CPU backup can need longer than a greeting to synthesize the next clause.
    // Keep a larger reserve until GPU preparation succeeds or after GPU release.
    // A short complete reply still flushes immediately at EOS.
    override val streamingStartupBufferMs: Int get() = when {
        !normalChatPlayback || gpuBundle == null -> 0
        gpuState == 1 -> 1_000
        else -> 2_400
    }
    private var npuPreparationAttempted = false
    @Volatile private var chatCpuWarmed = false
    private val prewarmYieldRequested = AtomicBoolean()
    private val cpuPhrases = ChatReplyPhraseCache()
    @Volatile private var lastCpuShortSynthesisMs: Long? = null
    @Volatile private var lastGpuShortSynthesisMs: Long? = null
    @Volatile private var openingPreparationDisabled = false
    private val memoryScope = CoroutineScope(SupervisorJob() + worker)
    private val memoryCallbacks = object : ComponentCallbacks2 {
        override fun onConfigurationChanged(newConfig: Configuration) = Unit
        override fun onLowMemory() = releaseGpuForMemory()
        override fun onTrimMemory(level: Int) {
            if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
                releaseGpuForMemory()
            }
        }
    }
    init { if (gpuBundle != null) applicationContext.registerComponentCallbacks(memoryCallbacks) }

    private fun releaseGpuForMemory() {
        if (closed.get() || gpuBundle == null) return
        memoryScope.launch { releaseGpuMemory() }
    }

    override suspend fun refreshGpuPreparation() {
        if (gpuBundle == null || gpuState != 0) return
        withContext(worker) {
            mutex.withLock { engine?.let { updateGpuState(it) } }
        }
    }

    override suspend fun releaseGpuMemory() {
        withContext(worker) {
            mutex.withLock {
                val active = engine ?: return@withLock
                if (closed.get() || gpuBundle == null || gpuState < 0) return@withLock
                active.generateWithConfigAndCallback("", config(prepareGpu = 3), LamiNativePcmCallback {})
                gpuState = -2
                Log.i("LamiSupertonic", "supertonic_gpu_memory_released fallback=cpu_fp32")
            }
        }
    }

    override val hasPendingPrewarm: Boolean get() = !closed.get() &&
        (normalChatPlayback && !chatCpuWarmed || gpuBundle != null && gpuState == 0)
    override fun requestSpeechPriority() { prewarmYieldRequested.set(true) }

    override suspend fun prewarm() {
        prewarmYieldRequested.set(false)
        val request = generation.get()
        withContext(worker) {
            if (!sarah) LamiPostalPronunciation.prepare(applicationContext.cacheDir)
            mutex.withLock {
                val active = requireEngine()
                updateGpuState(active)
                if (useUniDic && !LamiUniDicPronunciation.isPrepared) {
                    val started = SystemClock.elapsedRealtime()
                    try {
                        val entries = LamiUniDicPronunciation.prepare()
                        Log.i("LamiSupertonic", "supertonic_unidic_ready entries=$entries elapsed_ms=${SystemClock.elapsedRealtime() - started}")
                    } catch (failure: Exception) {
                        Log.w("LamiSupertonic", "supertonic_unidic_prepare_failed", failure)
                    }
                }
                if (gpuBundle != null) chatCpuWarmed = true
                if (normalChatPlayback && !chatCpuWarmed) {
                    val started = SystemClock.elapsedRealtime()
                    try {
                        checkCurrent(request)
                        val openings = if (preparedPhraseCacheEnabled) listOf("こんにちは。", "こんにちは！", "はい", "れきし",
                            "科学", "よーやく", "（めえる）", "ユウうつ")
                            else listOf("こんにちは。今日は何をお話ししましょうか。")
                        for (text in openings) {
                            checkCurrent(request)
                            if (prewarmYieldRequested.get()) {
                                Log.i("LamiSupertonic", "supertonic_chat_cpu_warm_yield reason=speech_requested elapsed_ms=${SystemClock.elapsedRealtime() - started}")
                                return@withLock
                            }
                            if (preparedPhraseCacheEnabled && cpuPhrases.get(text) != null) continue
                            val prosody = prosodyForText(text)
                            val synthesisStarted = SystemClock.elapsedRealtime()
                            val warm = active.generateWithConfigAndCallback(
                                nativeText(text),
                                config(
                                    vocoderFrames = vocoderFrames ?: LamiSupertonicVocoderWindowPolicy.SHORT_CHUNK_FRAMES,
                                    useNpu = false,
                                    speed = prosody.speed,
                                    denoiseSteps = prosody.denoiseSteps,
                                ),
                                LamiNativePcmCallback {},
                            )
                            checkCurrent(request)
                            check(warm.sampleRate == SUPERTONIC_SAMPLE_RATE && warm.samples.isNotEmpty())
                            if (text.codePointCount(0, text.length) <= SUPERTONIC_LIVE_CPU_MAX_CODE_POINTS &&
                                (generationStepsOverride ?: prosody.denoiseSteps ?: steps) == 5) {
                                lastCpuShortSynthesisMs = SystemClock.elapsedRealtime() - synthesisStarted
                            }
                            if (preparedPhraseCacheEnabled) {
                                val resampler = SupertonicAuditionResampler()
                                val parts = listOf(resampler.append(warm.samples), resampler.finish()).map(prosody::applyGain)
                                cpuPhrases.put(text, ChatReplyPacing.prepare(text, parts), SystemClock.elapsedRealtime() - synthesisStarted,
                                    keepWarm = true)
                            }
                        }
                        chatCpuWarmed = true
                        Log.i("LamiSupertonic", "supertonic_chat_cpu_warmed elapsed_ms=${SystemClock.elapsedRealtime() - started}")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        checkCurrent(request)
                        Log.w("LamiSupertonic", "supertonic_chat_cpu_warm_failed", failure)
                    }
                }
                updateGpuState(active)
                if (!prewarmYieldRequested.get() && npuPreparation != LamiSupertonicNpuPreparation.NONE && verifiedNpuBundle != null &&
                    LamiSupertonicStreamingRuntime.npuPreparationAvailable && !npuPreparationAttempted
                ) {
                    checkCurrent(request)
                    npuPreparationAttempted = true
                    prepareNpu(active, request)
                }
            }
        }
    }

    private suspend fun prepareNpu(active: OfflineTts, request: Long) {
        val mode = npuPreparation.name.lowercase()
        val started = SystemClock.elapsedRealtime()
        Log.i("LamiSupertonic", "supertonic_npu_prepare mode=$mode status=started")
        try {
            val result = active.generateWithConfigAndCallback("", config(prepareNpu = npuPreparation), LamiNativePcmCallback {})
            checkCurrent(request)
            val ready = result.sampleRate == SUPERTONIC_SAMPLE_RATE && result.samples.singleOrNull() == 0f
            val status = if (ready) "ready" else "unavailable"
            Log.i("LamiSupertonic", "supertonic_npu_prepare mode=$mode status=$status elapsed_ms=${SystemClock.elapsedRealtime() - started}")
        } catch (cancelled: CancellationException) {
            Log.i("LamiSupertonic", "supertonic_npu_prepare mode=$mode status=cancelled elapsed_ms=${SystemClock.elapsedRealtime() - started}")
            throw cancelled
        } catch (failure: Exception) {
            checkCurrent(request)
            Log.w("LamiSupertonic", "supertonic_npu_prepare mode=$mode status=failed reason=${failure.javaClass.simpleName}")
        } catch (failure: LinkageError) {
            checkCurrent(request)
            Log.w("LamiSupertonic", "supertonic_npu_prepare mode=$mode status=failed reason=${failure.javaClass.simpleName}")
        }
    }

    private suspend fun requireEngine(): OfflineTts {
        check(!closed.get()) { "Supertonic 3 の試聴は終了しています。" }
        engine?.let { return it }
        check(supertonicAvailability(directory, steps) == null) { "Supertonic 3 のモデルを開けません。" }
        verifiedNpuBundle = npuBundle?.let { bundle ->
            try {
                bundle.verify()
                bundle
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("LamiSupertonic", "supertonic_npu_fallback reason=verification_failed", failure)
                null
            }
        }
        verifiedGpuBundle = gpuBundle?.let { bundle ->
            try { bundle.verify(); bundle }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                gpuState = -1
                Log.w("LamiSupertonic", "supertonic_gpu_fallback reason=verification_failed", failure)
                null
            }
        }
        currentCoroutineContext().ensureActive()
        fun path(name: String) = directory.resolve(name).absolutePath
        val model = OfflineTtsModelConfig(
            supertonic = OfflineTtsSupertonicModelConfig(
                durationPredictor = path(DURATION), textEncoder = path(TEXT_ENCODER),
                vectorEstimator = verifiedGpuBundle?.estimator?.absolutePath ?: path(ESTIMATOR),
                vocoder = verifiedGpuBundle?.vocoder?.absolutePath ?: path(VOCODER),
                ttsJson = path(CONFIG), unicodeIndexer = path(INDEXER), voiceStyle = path(STYLE),
            ),
            numThreads = numThreads,
            provider = "cpu",
            debug = false,
        )
        val loaded = OfflineTts(config = OfflineTtsConfig(model = model, maxNumSentences = 1))
        if (loaded.sampleRate() != SUPERTONIC_SAMPLE_RATE) {
            loaded.release()
            error("Supertonic 3 のサンプルレートが一致しません。")
        }
        engine = loaded
        if (verifiedGpuBundle != null && gpuAccelerationEnabled) {
            val status = loaded.generateWithConfigAndCallback("", config(prepareGpu = 1), LamiNativePcmCallback {})
            gpuState = status.samples.singleOrNull()?.toInt() ?: -1
            Log.i("LamiSupertonic", "supertonic_gpu_prepare state=$gpuState asynchronous=true")
        }
        return loaded
    }

    private fun updateGpuState(active: OfflineTts): Boolean {
        if (verifiedGpuBundle == null || gpuState < 0) return false
        val memory = ActivityManager.MemoryInfo()
        (applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(memory)
        if (memory.lowMemory) {
            active.generateWithConfigAndCallback("", config(prepareGpu = 3), LamiNativePcmCallback {})
            gpuState = -2
            Log.i("LamiSupertonic", "supertonic_gpu_memory_released fallback=cpu_fp32")
            return false
        }
        val status = active.generateWithConfigAndCallback("", config(prepareGpu = 2), LamiNativePcmCallback {})
        val state = status.samples.singleOrNull()?.toInt() ?: -1
        if (state != gpuState) Log.i("LamiSupertonic", "supertonic_gpu_state state=$state")
        gpuState = state
        return state == 1
    }

    private fun config(
        vocoderFrames: Int? = null,
        prepareNpu: LamiSupertonicNpuPreparation = LamiSupertonicNpuPreparation.NONE,
        useNpu: Boolean = true,
        speed: Float = 1f,
        denoiseSteps: Int? = null,
        seed: Int? = null,
        useGpu: Boolean = true,
        prepareGpu: Int = 0,
    ): GenerationConfig {
        val actualSteps = generationStepsOverride ?: denoiseSteps ?: steps
        val extra = mutableMapOf("lang" to language, "seed" to (generationSeedOverride ?: seed ?: 42).toString(), "silence_duration" to "0")
        if (sarah) extra["max_len"] = "200"
        if (profileStages) extra["lami_supertonic_profile"] = "1"
        verifiedGpuBundle?.takeIf { prepareGpu != 0 || useGpu && gpuState == 1 && actualSteps in 5..7 }?.let { bundle ->
            extra["lami_supertonic_gpu_dir"] = bundle.directory.absolutePath
        }
        if (prepareGpu != 0) extra["lami_supertonic_gpu_prepare"] = prepareGpu.toString()
        verifiedNpuBundle?.takeIf { useNpu && actualSteps == 5 }?.let { bundle ->
            extra["lami_supertonic_npu_dir"] = bundle.directory.absolutePath
            extra["lami_supertonic_npu_native_dir"] = bundle.nativeDirectory.absolutePath
        }
        if (prepareNpu != LamiSupertonicNpuPreparation.NONE) {
            extra["lami_supertonic_npu_prepare"] = prepareNpu.nativeMode.toString()
        }
        if (vocoderFrames != null) {
            extra["lami_vocoder_chunk_frames"] = vocoderFrames.toString()
            extra["lami_vocoder_left_context"] = "24"
            vocoderTailFrames?.let { tail ->
                extra["lami_vocoder_tail_frames"] = tail.toString()
            }
        }
        return GenerationConfig(speed = speed, sid = 0, numSteps = actualSteps, extra = extra)
    }

    override suspend fun synthesize(text: String): FloatArray {
        val request = generation.get()
        val prosody = prosodyForText(text)
        return withContext(worker) {
            if (!sarah) LamiPostalPronunciation.prepare(applicationContext.cacheDir)
            mutex.withLock {
                val active = requireEngine()
                updateGpuState(active)
                checkCurrent(request)
                val audio = active.generateWithConfigAndCallback(nativeText(text), config(useNpu = !LamiSupertonicJapaneseText.prefersCpuDiction(text) && learned(text)?.cpu != true, speed = prosody.speed,
                    denoiseSteps = prosody.denoiseSteps, seed = learned(text)?.seed), LamiNativePcmCallback {})
                checkCurrent(request)
                check(audio.sampleRate == SUPERTONIC_SAMPLE_RATE && audio.samples.isNotEmpty()) {
                    "Supertonic 3 の合成音声を受け取れませんでした。"
                }
                val resampler = SupertonicAuditionResampler()
                prosody.applyGain(resampler.append(audio.samples) + resampler.finish()).also(LamiPcmContract::validate)
            }
        }
    }

    override suspend fun stream(text: String, emit: suspend (FloatArray) -> Unit) {
        if (ChatReplyPacing.isComma(text)) {
            emit(FloatArray(ChatReplyPacing.COMMA_PAUSE_MILLIS * LamiPcmContract.SAMPLE_RATE / 1_000))
        } else if (text.isBlank()) {
            val pause = ChatReplyPacing.minimumGapMillis(ChatReplyPacing.breakCount(text))
            if (pause > 0) emit(FloatArray(pause * LamiPcmContract.SAMPLE_RATE / 1_000))
        } else streamPhrase(text, emit)
    }

    override suspend fun streamReply(phrases: Flow<String>, emit: suspend (FloatArray) -> Unit) {
        val genieXNpu = currentCoroutineContext()[LiveConversationGenieXNpu]
        val sentenceProgress = currentCoroutineContext()[LivePcmSentencePauses]?.takeIf { it.trackSynthesisPace }
        var phraseIndex = 0
        var cpuForReply: Boolean? = null
        var pendingBreaks = 0
        var previousQuietFrames = 0
        var hasSpeech = false
        var afterExample = false
        var afterComma = false
        phrases.collect { phrase ->
            if (ChatReplyPacing.isComma(phrase)) {
                afterComma = true
                return@collect
            }
            if (phrase.isBlank()) {
                pendingBreaks = (pendingBreaks + ChatReplyPacing.breakCount(phrase)).coerceAtMost(2)
                return@collect
            }
            // GenieX holds the NPU throughout decoding. Keep this reply on CPU once
            // it starts there, including the phrases prefetched after decoding ends.
            if (cpuForReply == null) cpuForReply = normalChatPlayback && genieXNpuActivity.active && gpuBundle == null
            val spacing = ChatReplyPacing.additionalSilenceFrames(pendingBreaks, previousQuietFrames, hasSpeech, afterExample, afterComma)
            if (spacing > 0) emit(FloatArray(spacing))
            pendingBreaks = 0
            if (normalChatPlayback && gpuBundle == null) {
                // Light5 is faster than playback. Prepare one short phrase while the previous
                // phrase plays, so quiet tails can be shortened without waiting for the reply.
                val opening = phraseIndex == 0
                val presentation = currentCoroutineContext()[ChatReplyAudioPresentation]
                if (phraseIndex == 1) presentation?.followingPhraseStarted?.complete(Unit)
                val request = generation.get()
                check(!closed.get()) { "Supertonic 3 の試聴は終了しています。" }
                checkCurrent(request)
                val qualityCpu = expressiveProsody && (generationStepsOverride ?: prosodyForText(phrase).denoiseSteps ?: steps) != 5
                val cacheCpu = preparedPhraseCacheEnabled && (cpuForReply == true || npuBundle == null || qualityCpu || learned(phrase)?.cpu == true)
                val observation = SpeechQualityCapture.current()
                val cacheKey = if (observation != null && observation.snapshot.rules.isNotEmpty())
                    observation.cacheKey(phrase, baseNativeText(phrase)) else phrase
                val cached = if (cacheCpu) cpuPhrases.get(cacheKey) else null
                var actualCpu = cached != null || cpuForReply == true || npuBundle == null || qualityCpu ||
                    LamiSupertonicJapaneseText.prefersCpuDiction(phrase) || learned(phrase)?.cpu == true
                val started = SystemClock.elapsedRealtime()
                val prepared = cached?.pcm ?: run {
                    val parts = mutableListOf<FloatArray>()
                    streamPhrase(phrase, { parts += it.copyOf() }, genieXNpu, phraseIndex, forceCpu = cpuForReply == true,
                        onBackend = { actualCpu = it })
                    ChatReplyPacing.prepare(phrase, parts).also {
                        checkCurrent(request)
                        if (cacheCpu) cpuPhrases.put(cacheKey, it, SystemClock.elapsedRealtime() - started)
                    }
                }
                if (cached != null) {
                    currentCoroutineContext()[LiveConversationTtsTrace]?.mark(if (opening) "supertonic_cpu_opening_cached" else "supertonic_cpu_phrase_cached")
                    Log.i("LamiSupertonic", "supertonic_route backend=cpu reason=${if (cpuForReply == true) "geniex_npu_reply" else if (qualityCpu) "quality_phrase" else "cpu_reply"} phrase=${phraseIndex + 1} cache=hit")
                }
                phraseIndex++
                if (opening && (cpuForReply == true || qualityCpu || learned(phrase)?.cpu == true || cached != null && npuBundle == null)) {
                    // On this shared CPU/NPU workload a longer second clause can take
                    // more time to synthesize than a greeting takes to play.
                    presentation?.startupReserveMillis = ChatReplyPacing.cpuOpeningReserveMillis(prepared.size)
                    // Preserve the original head start after the next text arrives; reuse must
                    // not spend that head start waiting for the LLM to finish the next clause.
                    presentation?.startupTextLeadMillis = when {
                        cached != null -> cached.synthesisMillis.coerceAtMost(750L)
                        phrase == "はい" -> 750L
                        else -> 0L
                    }
                }
                if (phraseIndex == 2) presentation?.followingPhraseReady?.complete(Unit)
                for (block in prepared.blocks()) emit(block)
                observation?.offer(phrase, baseNativeText(phrase), generationStepsOverride ?: prosodyForText(phrase).denoiseSteps ?: steps,
                    actualCpu, prepared,
                    comparisonProfile(phrase, cpuForReply == true))
                previousQuietFrames = prepared.trailingQuietFrames()
            } else {
                val observation = SpeechQualityCapture.current()?.takeIf { it.collecting }
                val samples = observation?.let { SpeechQualityStreamSamples() }
                val leading = if (normalChatPlayback && gpuBundle != null) LamiSupertonicLeadingPcm() else null
                var synthesisStartedAt = sentenceProgress?.let { SystemClock.elapsedRealtime() }
                val forward: suspend (FloatArray) -> Unit = { block ->
                    synthesisStartedAt?.let {
                        sentenceProgress?.recordFirstAudioTime(phrase.codePointCount(0, phrase.length), SystemClock.elapsedRealtime() - it)
                        synthesisStartedAt = null
                    }
                    samples?.add(block)
                    emit(block)
                }
                var actualCpu = npuBundle == null
                streamPhrase(phrase, { block ->
                    if (leading == null) forward(block) else leading.append(block)?.let { forward(it) }
                }, genieXNpu, phraseIndex++,
                    onBackend = { actualCpu = it })
                leading?.finish()?.let { forward(it) }
                if (leading != null && leading.trimmedFrames > 0) {
                    Log.i("LamiSupertonic", "supertonic_leading_quiet_trim frames=${leading.trimmedFrames} guard_ms=80")
                }
                observation?.offer(phrase, baseNativeText(phrase), generationStepsOverride ?: prosodyForText(phrase).denoiseSteps ?: steps,
                    actualCpu, samples?.finish(), comparisonProfile(phrase, forceCpu = false))
                previousQuietFrames = 0
            }
            hasSpeech = true
            afterExample = ChatReplyPacing.isExampleLabel(phrase)
            afterComma = false
        }
        // A completed one-phrase reply already has all its PCM; no opening reserve is needed.
        currentCoroutineContext()[ChatReplyAudioPresentation]?.followingPhraseReady?.complete(Unit)
    }


    private data class LiveOpeningSignature(
        val generation: Long,
        val nativeText: String,
        val prosody: SupertonicPhraseProsody,
        val steps: Int,
        val seed: Int,
        val pronunciationFingerprint: String,
        val gpu: Boolean,
    )

    override val canPrepareLiveOpening: Boolean get() {
        if (closed.get() || engine == null || steps != 5 || openingPreparationDisabled ||
            !LamiSupertonicStreamingRuntime.available || useUniDic && !LamiUniDicPronunciation.isPrepared) return false
        val previous = if (gpuBundle == null) lastCpuShortSynthesisMs
            else lastGpuShortSynthesisMs.takeIf { gpuState == 1 }
        // Only a backend which has already synthesized a short phrase within the
        // budget may speculate. No model load, GPU preparation or HTP work starts here.
        return previous != null && previous in 0..250L
    }

    private fun liveOpeningSignature(text: String): LiveOpeningSignature? {
        if (closed.get() || text.codePointCount(0, text.length) !in 1..SUPERTONIC_LIVE_CPU_MAX_CODE_POINTS ||
            useUniDic && !LamiUniDicPronunciation.isPrepared) return null
        val prosody = prosodyForText(text)
        val actualSteps = generationStepsOverride ?: prosody.denoiseSteps ?: steps
        if (actualSteps != 5) return null
        val native = nativeText(text)
        if (native.codePointCount(0, native.length) !in 1..32) return null
        if (gpuBundle != null && (gpuState != 1 || LamiSupertonicJapaneseText.prefersCpuDiction(text) ||
            learned(text)?.cpu == true)) return null
        return LiveOpeningSignature(generation.get(), native, prosody, actualSteps,
            generationSeedOverride ?: learned(text)?.seed ?: 42,
            liveOpeningPronunciationFingerprint(SpeechQualityCapture.current()?.snapshot), gpuBundle != null)
    }

    override suspend fun prepareLiveOpening(text: String, emit: suspend (FloatArray) -> Unit): Any? {
        if (!canPrepareLiveOpening) return null
        val signature = liveOpeningSignature(text) ?: return null
        if (normalChatPlayback && gpuBundle == null && preparedPhraseCacheEnabled) {
            val cacheKey = SpeechQualityCapture.current()?.cacheKey(text, baseNativeText(text)) ?: text
            if (cpuPhrases.get(cacheKey) != null) return null
        }
        val began = SystemClock.elapsedRealtime()
        return try {
            // A speculative LLM holds HTP. Use the already warm CPU fallback, or the
            // already warm GPU voice, with exactly the selected voice/prosody rules.
            streamPhrase(text, emit, forceCpu = gpuBundle == null, requireWarmGpu = gpuBundle != null)
            currentCoroutineContext().ensureActive()
            signature.takeIf { SystemClock.elapsedRealtime() - began < LIVE_OPENING_PCM_ACCEPTANCE_BUDGET_MS &&
                it == liveOpeningSignature(text) }
        } finally {
            // This is an acceptance deadline, not a promise that synchronous JNI
            // can be interrupted. streamSupertonicNativePcm drains it before return.
            if (SystemClock.elapsedRealtime() - began >= LIVE_OPENING_PCM_ACCEPTANCE_BUDGET_MS)
                disableLiveOpeningPreparation()
        }
    }

    override fun disableLiveOpeningPreparation() { openingPreparationDisabled = true }

    private suspend fun streamPhrase(
        text: String,
        emit: suspend (FloatArray) -> Unit,
        genieXNpu: LiveConversationGenieXNpu? = null,
        phraseIndex: Int = 0,
        forceCpu: Boolean = false,
        requireWarmGpu: Boolean = false,
        onBackend: ((Boolean) -> Unit)? = null,
    ) {
        val prepared = currentCoroutineContext()[CommittedLiveOpeningPcm]
        if (prepared != null && prepared.replay(this, text, liveOpeningSignature(text), emit)) {
            onBackend?.invoke(gpuBundle == null)
            return
        }
        if (!LamiSupertonicStreamingRuntime.available) {
            emit(synthesize(text))
            return
        }
        val request = generation.get()
        // The measured adaptive policy keeps early playback for short Japanese clauses.
        val textLength = text.codePointCount(0, text.length)
        val prosody = prosodyForText(text)
        val resampler = SupertonicAuditionResampler()
        var nativeSamples = 0L
        var hasSignal = false
        var usedCpu = false
        var usedGpu = false
        val synthesisStarted = SystemClock.elapsedRealtime()
        streamSupertonicNativePcm(
            nativeDispatcher = worker,
            generate = { accept ->
                if (!sarah) LamiPostalPronunciation.prepare(applicationContext.cacheDir)
                val trace = currentCoroutineContext()[LiveConversationTtsTrace]
                val queuedAt = SystemClock.elapsedRealtime()
                trace?.mark("supertonic_mutex_wait_start")
                mutex.withLock {
                    val acquiredAt = SystemClock.elapsedRealtime()
                    trace?.mark("supertonic_mutex_wait_end")
                    val active = requireEngine()
                    val gpuReady = updateGpuState(active)
                    checkCurrent(request)
                    if (requireWarmGpu && !gpuReady) throw CancellationException("Warm GPU voice is no longer available")
                    val spoken = nativeText(text)
                    val frames = LamiSupertonicVocoderWindowPolicy.select(spoken, vocoderFrames)
                    val callback = LamiNativePcmCallback { chunk ->
                        if (chunk.isNotEmpty() && generation.get() == request) {
                            nativeSamples += chunk.size
                            accept(chunk)
                        }
                    }
                    val qualityCpu = (generationStepsOverride ?: prosody.denoiseSteps ?: steps) != 5
                    val dictionCpu = !sarah &&
                        (LamiSupertonicJapaneseText.prefersCpuDiction(text) || learned(text)?.cpu == true)
                    val useCpu = verifiedNpuBundle != null && (forceCpu || qualityCpu || dictionCpu ||
                        textLength in 1..SUPERTONIC_LIVE_CPU_MAX_CODE_POINTS &&
                            genieXNpu?.selectCpuForShortPhrase(phraseIndex) == true)
                    val gpuSteps = generationStepsOverride ?: prosody.denoiseSteps ?: steps
                    val requestedGpu = gpuReady && gpuSteps in 5..7 && !dictionCpu && !forceCpu
                    usedGpu = requestedGpu
                    usedCpu = !requestedGpu && (verifiedNpuBundle == null || useCpu)
                    onBackend?.invoke(usedCpu)
                    if (useCpu) {
                        val stage = if (forceCpu) "supertonic_cpu_geniex_reply" else if (qualityCpu) "supertonic_cpu_quality_phrase"
                            else if (dictionCpu) "supertonic_cpu_diction_phrase"
                            else if (phraseIndex == 0) "supertonic_cpu_opening" else "supertonic_cpu_second_phrase"
                        currentCoroutineContext()[LiveConversationTtsTrace]?.mark(stage)
                        Log.i("LamiSupertonic", "supertonic_route backend=cpu reason=${if (forceCpu) "geniex_npu_reply" else if (qualityCpu) "quality_phrase" else if (dictionCpu) "diction_label" else "overlapping_geniex"} phrase=${phraseIndex + 1}")
                    }
                    val requestedNpu = verifiedNpuBundle != null && !useCpu
                    if (gpuBundle != null) {
                        trace?.mark(if (requestedGpu) "supertonic_gpu_phrase" else "supertonic_gpu_cpu_fallback")
                        Log.i("LamiSupertonic", "supertonic_route requested_backend=${if (requestedGpu) "gpu" else "cpu"} precision=${if (verifiedGpuBundle != null) "fp32" else "int8"} state=$gpuState phrase=${phraseIndex + 1}")
                    }
                    if (!requestedGpu) trace?.voiceRequest(requestedNpu)
                    val generatedAt = SystemClock.elapsedRealtime()
                    val audio = try {
                        active.generateWithConfigAndCallback(spoken, config(frames, useNpu = !useCpu, speed = prosody.speed,
                            denoiseSteps = prosody.denoiseSteps, seed = learned(text)?.seed, useGpu = requestedGpu), callback)
                    } finally {
                        if (BuildConfig.DEBUG && trace != null) Log.i("LamiLiveCompute",
                            "trace_id=${trace.id} requested_backend=${if (requestedGpu) "gpu" else if (requestedNpu) "npu" else "cpu"} mutex_wait_ms=${acquiredAt - queuedAt} " +
                                "call_start_ms=$generatedAt call_ms=${SystemClock.elapsedRealtime() - generatedAt}")
                    }
                    checkCurrent(request)
                    check(audio.sampleRate == SUPERTONIC_SAMPLE_RATE && nativeSamples > 0 &&
                        nativeSamples == audio.samples.size.toLong()) {
                        "Supertonic 3 の逐次音声を受け取れませんでした。"
                    }
                }
            },
            consume = { pcm ->
                checkCurrent(request)
                val samples = prosody.applyGain(resampler.append(pcm))
                hasSignal = hasSignal || samples.any { kotlin.math.abs(it) > 0.00001f }
                if (samples.isNotEmpty()) emit(samples)
            },
        )
        checkCurrent(request)
        val tail = prosody.applyGain(resampler.finish())
        check(hasSignal || tail.any { kotlin.math.abs(it) > 0.00001f }) { "Supertonic 3 が無音を返しました。" }
        if (tail.isNotEmpty()) emit(tail)
        if (textLength in 1..SUPERTONIC_LIVE_CPU_MAX_CODE_POINTS &&
            (generationStepsOverride ?: prosody.denoiseSteps ?: steps) == 5) {
            val elapsed = SystemClock.elapsedRealtime() - synthesisStarted
            if (usedGpu) lastGpuShortSynthesisMs = elapsed
            else if (usedCpu) lastCpuShortSynthesisMs = elapsed
        }
    }

    private suspend fun checkCurrent(request: Long) {
        currentCoroutineContext().ensureActive()
        if (generation.get() != request) throw CancellationException("Supertonic audition stopped")
    }

    override fun cancel() {
        generation.incrementAndGet()
    }

    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        cancel()
        try {
            withContext(NonCancellable + worker) {
                mutex.withLock {
                    engine?.release()
                    engine = null
                }
            }
        } finally {
            if (gpuBundle != null) applicationContext.unregisterComponentCallbacks(memoryCallbacks)
            memoryScope.cancel()
            cpuPhrases.clear()
            worker.close()
        }
    }
}
