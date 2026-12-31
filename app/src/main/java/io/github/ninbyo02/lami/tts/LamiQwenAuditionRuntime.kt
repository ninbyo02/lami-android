package io.github.ninbyo02.lami.tts

import android.os.SystemClock
import android.util.Log
import io.github.ninbyo02.lami.BuildConfig
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.json.JSONArray
import org.pytorch.executorch.EValue
import org.pytorch.executorch.Module
import org.pytorch.executorch.Tensor

private const val WIDTH = 1024
private const val CODEBOOK_SIZE = 2048
private const val CODE_GROUPS = 16
private const val REALTIME_MAX_CODEC_FRAMES = 128
private class QwenCodecFrameLimitException : IllegalStateException("Qwen3-TTS が区間のフレーム上限に達しました")
private const val FIRST_STREAM_FRAMES = 8
private const val FIRST_STATEFUL_BATCH_FRAMES = 2
private const val STATEFUL_BATCH_FRAMES = LamiQwenStatefulWaveform.MAX_BATCH_FRAMES
private const val STATEFUL_BATCH_CAPACITY = 1 +
    (LamiQwenStatefulWaveform.MAX_FRAMES - FIRST_STATEFUL_BATCH_FRAMES + STATEFUL_BATCH_FRAMES - 1) /
    STATEFUL_BATCH_FRAMES
private const val PAIRED_BATCH_CAPACITY = 1 +
    (LamiQwenBundleContract.MAIN_CAPACITY - FIRST_STATEFUL_BATCH_FRAMES + STATEFUL_BATCH_FRAMES - 1) /
    STATEFUL_BATCH_FRAMES

/** Only this process's scheduling metadata; never captures general process status. */
private fun qwenOwnScheduling(): JSONObject {
    val tid = android.os.Process.myTid()
    fun cpuset(path: String): Any = runCatching {
        File(path).bufferedReader().use { reader ->
            val characters = CharArray(256)
            val count = reader.read(characters)
            if (count < 0) "" else String(characters, 0, count).trim()
        }
    }.getOrElse { JSONObject.NULL }
    val affinity: Any = runCatching {
        File("/proc/self/task/$tid/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("Cpus_allowed_list:") }?.substringAfter(':')?.trim()
        } ?: JSONObject.NULL
    }.getOrElse { JSONObject.NULL }
    return JSONObject().put("thread_id", tid)
        .put("process_cpuset", cpuset("/proc/self/cpuset"))
        .put("thread_cpuset", cpuset("/proc/self/task/$tid/cpuset"))
        .put("cpus_allowed_list", affinity)
}

internal data class LamiQwenPredictorTiming(
    val forwardNanos: Long,
    val headNanos: Long,
    val sampleNanos: Long,
    val embeddingNanos: Long,
)

internal data class LamiQwenPairedCodes(val codes: List<LongArray>, val pairedFrames: Int, val singleFrames: Int)

internal data class LamiQwenOverlappedCodes(val codes: List<LongArray>, val overlapNanos: Long)

internal enum class LamiQwenCpuWaveformStage { LOAD_START, LOAD_END, FORWARD_START, FORWARD_END }
internal enum class LamiQwenWaveformRoute { GPU, CPU }

internal fun qwenPcmReadyForPlayback(
    totalSamples: Int,
    bufferedSamples: Int,
    allowPartialPlayback: Boolean,
    playbackLeadSamples: Int = 0,
): Boolean {
    val remaining = totalSamples - bufferedSamples
    return remaining == 0 || (allowPartialPlayback &&
        bufferedSamples + playbackLeadSamples >= 2 * remaining + LamiPcmContract.SAMPLE_RATE)
}

internal interface LamiQwenCodeStage : AutoCloseable {
    fun reset()
    suspend fun step(hidden: FloatArray, position: Int, checkActive: suspend () -> Unit): FloatArray
    suspend fun startFrame(hidden: FloatArray, embedding: FloatArray, checkActive: suspend () -> Unit): FloatArray {
        reset()
        step(hidden, 0, checkActive)
        return step(embedding, 1, checkActive)
    }
    suspend fun lastStep(hidden: FloatArray, position: Int, checkActive: suspend () -> Unit): FloatArray =
        step(hidden, position, checkActive)
}

/** Reuses the verified Japanese CustomVoice frontend, stateless KV programs and causal PCM decoder. */
internal class LamiQwenAuditionRuntime private constructor(
    private val bundle: LamiQwenBundleContract,
    mainModule: Module?,
    predictorModule: Module?,
    private var speechDecoder: Module?,
    private var gpuWaveform: LamiQwenLiteRtDecoder?,
    private val openGpuWaveform: (() -> LamiQwenLiteRtDecoder)?,
    private val statefulWaveformBundle: LamiQwenGpuBundle?,
    private val pairedPredictorBundle: LamiQwenGpuBundle?,
    private val allowCpuWaveform: Boolean,
    talkerOverride: LamiQwenCodeStage?,
    predictorOverride: LamiQwenCodeStage?,
    private val optimizePredictor: Boolean,
    internal val usesDeltaPredictor: Boolean,
    internal val usesBatchedPredictor: Boolean,
    internal val usesInt8Predictor: Boolean,
    internal val usesBf16Predictor: Boolean,
    internal val usesBf16DiagnosticHeads: Boolean,
    private val realtimeAssets: LamiQwenRealtimeAssets?,
    private val tailStudent: LamiQwenTailStudent?,
) {
    internal val usesRealtime: Boolean get() = realtimeAssets != null
    internal val supportsCodecPipeline: Boolean get() = usesRealtime && realtimeSchedule == "overlap"
    private val realtimePredictorSelector = if (usesRealtime) selectedRealtimePredictor() else null
    private val realtimePredictorBackend = when {
        !usesRealtime -> null
        predictorOverride is LamiQwenRealtimePredictorStage -> "native_runtime"
        predictorOverride is LamiQwenBf16Stage -> "bf16_storage_fp32_exact"
        else -> "reference_fp32_cache32"
    }
    // Preserve the original voice's complete short utterances; streaming owners bound incoming text.
    private val realtimeSegmentation = if (usesRealtime && BuildConfig.DEBUG) {
        (System.getProperty(REALTIME_SEGMENTATION_PROPERTY) ?: "reference").also {
            require(it == "low_latency" || it == "reference") { "Unknown realtime segmentation: $it" }
        }
    } else "reference"
    private val realtimeSchedule = if (usesRealtime && BuildConfig.DEBUG) {
        (System.getProperty(REALTIME_SCHEDULE_PROPERTY) ?: "overlap").also {
            require(it == "overlap" || it == "codes_first") { "Unknown realtime schedule: $it" }
        }
    } else "overlap"
    private val realtimeSamplerTopK = if (usesRealtime && BuildConfig.DEBUG) {
        System.getProperty("lami.qwen.realtime.topK")?.let { value ->
            requireNotNull(value.toIntOrNull()).also { require(it in 1..50) }
        } ?: 50
    } else 50
    private val realtimeWaveformThreads: Int? = if (usesRealtime) {
        System.getProperty("lami.qwen.realtime.waveformThreads")?.let { value ->
            requireNotNull(value.toIntOrNull()).also { require(it in 1..8) }
        } ?: 2
    } else null
    @Volatile private var activeRealtimeTiming: RealtimeTiming? = null
    private val realtimeTimingHistory = ArrayDeque<RealtimeTiming>()
    private var nextRealtimeTiming = 0L
    private val completedSegments = AtomicLong()
    private val completedCodecFrames = AtomicLong()
    private val decodedWaveformSamples = AtomicLong()
    private val fullDecoderFallbacks = AtomicLong()
    private val lastAttemptFrames = AtomicInteger()
    @Volatile private var lastAttemptStatus = "not_started"
    @Volatile private var lastAttemptCodes = LongArray(128 * CODE_GROUPS)
    @Volatile private var lastAttemptTokenIds = IntArray(0)
    @Volatile private var lastAttemptPrefillSha = ""
    @Volatile private var lastAttemptFirstHidden = FloatArray(0)
    @Volatile private var lastAttemptFirstLogits = FloatArray(0)
    private val root = bundle.root
    private val head = Matrix(root.resolve("main.head.f32"), 3072)
    private val embedding = Matrix(root.resolve("main.embedding.f32"), 3072)
    private val projected = Matrix(root.resolve("text_frontend/projected-text.f32"), 151936)
    private val tokenizer = LamiQwenTokenizer.load(root.resolve("text_frontend"))
    private val frontend = LamiVoiceTextFrontend(tokenizer, projected::row, embedding::row)
    private val predictorHeads = List(CODE_GROUPS - 1) {
        Matrix(root.resolve("cp.head.$it.f32"), CODEBOOK_SIZE,
            packed = optimizePredictor, packedBf16 = usesBf16DiagnosticHeads)
    }
    private val parallelHeadStage: ((FloatBuffer, FloatArray) -> FloatArray?)? = when {
        usesRealtime && predictorOverride is LamiQwenRealtimePredictorStage -> predictorOverride::scorePackedHead
        usesRealtime && predictorOverride is LamiQwenBf16Stage -> predictorOverride::scorePackedHead
        usesRealtime -> null
        BuildConfig.DEBUG && Log.isLoggable("LamiQwenParallelHeads", Log.DEBUG) ->
            (predictorOverride as? LamiQwenBf16Stage)?.let { it::scorePackedHead }
        else -> null
    }
    private val predictorEmbeddings = List(CODE_GROUPS - 1) { Matrix(root.resolve("cp.embedding.$it.f32"), CODEBOOK_SIZE) }
    private val main = talkerOverride ?: Decoder(requireNotNull(mainModule), 28,
        LamiQwenBundleContract.MAIN_CAPACITY, 3, bundle.manifest)
    private val predictor = predictorOverride ?: Decoder(
        requireNotNull(predictorModule), 5,
        if (usesDeltaPredictor || usesInt8Predictor) LamiQwenGpuBundle.PREDICTOR_CAPACITY else LamiQwenBundleContract.CP_CAPACITY,
        1, bundle.manifest, deltaOutputs = usesDeltaPredictor, batchStart = usesBatchedPredictor,
    )
    private val codecAllowed = (0 until CODEBOOK_SIZE).toSet()
    private val codecWithEos = codecAllowed + QWEN_CODEC_EOS
    private var gpuWaveformUnavailable = false
    private var statefulWaveform: LamiQwenStreamingWaveform? = null
    private var statefulWaveformUnavailable = false
    private var realtimeFullFallback = false
    private var pairedPredictor: LamiQwenBf16PairStage? = null
    private var pairedPredictorUnavailable = false
    private var overlapUnavailable = false
    private var nextOverlapGroup = 0L

    val hasPreparedStatefulWaveform: Boolean get() = statefulWaveform != null

    val supportsStageOverlap: Boolean
        get() = usesBf16Predictor && main is LamiQwenLiteRtTalker && !overlapUnavailable

    internal val residentWaveformRoute: LamiQwenWaveformRoute?
        get() = when {
            gpuWaveform != null -> LamiQwenWaveformRoute.GPU
            speechDecoder != null -> LamiQwenWaveformRoute.CPU
            else -> null
        }

    suspend fun split(text: String): List<String> {
        val paragraphs = if (usesRealtime) LamiQwenTextChunks.paragraphs(text) else listOf(text)
        val pieces = if (usesRealtime && realtimeSegmentation == "low_latency")
            paragraphs.flatMap { QwenRealtimePhrasePolicy.split(it) } else paragraphs
        val capacity = LamiQwenBundleContract.MAIN_CAPACITY
        val maxAudioFrames = if (usesRealtime) REALTIME_MAX_CODEC_FRAMES else capacity
        return pieces.flatMap { piece ->
            LamiQwenTextChunks.split(piece, capacity, maxAudioFrames) {
                LamiVoiceTextFrontend.prefillSize(it, tokenizer)
            }
        }
    }

    internal fun realtimeDiagnostics(includeAttempt: Boolean = false): JSONObject = JSONObject().apply {
        put("backend", if (usesRealtime) "native_adaptive64_128_256" else "legacy")
        put("codebooks", CODE_GROUPS)
        put("completed_segments", completedSegments.get())
        put("eos_segments", completedSegments.get())
        put("codec_frames", completedCodecFrames.get())
        put("waveform_samples", decodedWaveformSamples.get())
        put("full_decoder_fallbacks", fullDecoderFallbacks.get())
        if (usesRealtime) {
            put("sampler_top_k", realtimeSamplerTopK)
            put("predictor_requested_selector", realtimePredictorSelector)
            put("predictor_backend", realtimePredictorBackend)
            put("text_segmentation", realtimeSegmentation)
            put("schedule", realtimeSchedule)
            put("cross_segment_pipeline", supportsCodecPipeline)
            put("experimental_tail", tailStudent?.diagnostics() ?: JSONObject.NULL)
        }
        if (usesRealtime && includeAttempt) {
            val count = lastAttemptFrames.get()
            val codes = lastAttemptCodes
            put("last_attempt_status", lastAttemptStatus)
            put("last_attempt_frames", count)
            put("last_attempt_codes", JSONArray().apply {
                repeat(count) { frame -> put(JSONArray().apply {
                    repeat(CODE_GROUPS) { group -> put(codes[frame * CODE_GROUPS + group]) }
                }) }
            })
            put("last_attempt_token_ids", JSONArray(lastAttemptTokenIds.toList()))
            put("last_attempt_prefill_sha256_f32le", lastAttemptPrefillSha)
            put("last_attempt_first_hidden", JSONArray(lastAttemptFirstHidden.toList()))
            put("last_attempt_first_main_logits", JSONArray(lastAttemptFirstLogits.toList()))
            put("sampler_seed", 42)
            put("process_scheduler", qwenOwnScheduling())
            val timings = synchronized(realtimeTimingHistory) { realtimeTimingHistory.toList() }
            put("recent_attempt_timings", JSONArray().apply { timings.forEach { put(it.snapshot()) } })
        }
        put("waveform_threads", if (usesRealtime && statefulWaveform?.backend == "executorch_cpu")
            realtimeWaveformThreads else JSONObject.NULL)
        put("waveform_backend", statefulWaveform?.backend ?: JSONObject.NULL)
        put("waveform_hardware_evidence", statefulWaveform?.hardwareEvidence ?: JSONObject.NULL)
        put("waveform_requested_selector", realtimeAssets?.waveformSelector ?: JSONObject.NULL)
        put("waveform_precision", statefulWaveform?.precision ?: JSONObject.NULL)
        put("waveform_requested_precision", realtimeAssets?.waveformPrecision ?: JSONObject.NULL)
        put("waveform_requested_threads", realtimeWaveformThreads ?: JSONObject.NULL)
        put("prefix_hits", (main as? LamiQwenAdaptiveTalker)?.prefixHits ?: 0)
        put("cache_growths", (main as? LamiQwenAdaptiveTalker)?.cacheGrowths ?: 0)
        (predictor as? LamiQwenRealtimePredictorStage)?.let { put("predictor", JSONObject(it.diagnostics())) }
    }

    /** Bounded wall-clock stage measurements; busy stages may overlap and must not be added as elapsed time. */
    private class RealtimeTiming(val sequence: Long) {
        val startedNs = System.nanoTime()
        private val generationScheduler = qwenOwnScheduling()
        @Volatile var frontendEndNs = 0L
        @Volatile var prefillEndNs = 0L
        @Volatile var firstCodeNs = 0L
        @Volatile var eosNs = 0L
        @Volatile var codesReturnedNs = 0L
        @Volatile var firstEmitNs = 0L
        @Volatile var lastEmitReturnedNs = 0L
        @Volatile var talkerBusyNs = 0L
        @Volatile var predictorBusyNs = 0L
        @Volatile var predictorForwardNs = 0L
        @Volatile var predictorHeadNs = 0L
        @Volatile var predictorSampleNs = 0L
        @Volatile var predictorEmbeddingNs = 0L
        @Volatile var codesFirstReport: QwenCodesFirstPcmReport? = null
        private var decoderBusyNs = 0L
        private val decodeBatches = ArrayList<LongArray>(16)

        @Synchronized
        fun decoded(started: Long, ended: Long, frames: Int) {
            decoderBusyNs += ended - started
            // The model accepts at most128 frames. Bound even diagnostic-only callers.
            if (decodeBatches.size < 128) decodeBatches += longArrayOf(started, ended, frames.toLong())
        }

        @Synchronized
        fun snapshot(): JSONObject = JSONObject().apply {
            fun millis(absoluteNs: Long): Any =
                if (absoluteNs == 0L) JSONObject.NULL else (absoluteNs - startedNs) / 1e6
            put("sequence", sequence)
            put("generation_scheduler", generationScheduler)
            put("time_origin", "segment_generation_start")
            put("generation_start_monotonic_ns", startedNs)
            put("frontend_end_ms", millis(frontendEndNs))
            put("prefill_end_ms", millis(prefillEndNs))
            put("first_codec_frame_ms", millis(firstCodeNs))
            put("codec_eos_ms", millis(eosNs))
            put("codes_returned_ms", millis(codesReturnedNs))
            put("first_decode_start_ms", millis(decodeBatches.firstOrNull()?.get(0) ?: 0L))
            put("first_decode_end_ms", millis(decodeBatches.firstOrNull()?.get(1) ?: 0L))
            put("last_decode_end_ms", millis(decodeBatches.lastOrNull()?.get(1) ?: 0L))
            put("first_emit_ms", millis(firstEmitNs))
            put("last_emit_returned_ms", millis(lastEmitReturnedNs))
            put("code_busy_times_complete", eosNs != 0L)
            put("talker_busy_ms", talkerBusyNs / 1e6)
            put("predictor_busy_ms", predictorBusyNs / 1e6)
            put("predictor_forward_ms", predictorForwardNs / 1e6)
            put("predictor_heads_ms", predictorHeadNs / 1e6)
            put("predictor_sampling_ms", predictorSampleNs / 1e6)
            put("predictor_embedding_ms", predictorEmbeddingNs / 1e6)
            put("decoder_busy_ms", decoderBusyNs / 1e6)
            codesFirstReport?.let { report ->
                put("codes_first_total_frames", report.totalFrames)
                put("codes_first_release_after_decoded_frames", report.firstEmitAfterDecodedFrames)
                put("codes_first_observed_full_batches_at_release", report.observedFullBatchesAtRelease)
                put("codes_first_worst_decode_ms_per_frame_at_release", report.worstNanosPerFrameAtRelease / 1e6)
            }
            put("decoder_batches", JSONArray().apply {
                decodeBatches.forEach { batch -> put(JSONObject()
                    .put("start_ms", millis(batch[0])).put("end_ms", millis(batch[1]))
                    .put("busy_ms", (batch[1] - batch[0]) / 1e6).put("codec_frames", batch[2])) }
            })
        }
    }

    private fun beginRealtimeTiming(): RealtimeTiming = RealtimeTiming(nextRealtimeTiming++).also {
        activeRealtimeTiming = it
        synchronized(realtimeTimingHistory) {
            if (realtimeTimingHistory.size == 8) realtimeTimingHistory.removeFirst()
            realtimeTimingHistory.addLast(it)
        }
    }

    private fun timedStatefulDecode(
        decoder: LamiQwenStreamingWaveform,
        batch: LongArray,
        timing: RealtimeTiming? = if (usesRealtime) activeRealtimeTiming else null,
    ): FloatArray {
        if (timing == null) return decoder.append(batch)
        val started = System.nanoTime()
        try { return decoder.append(batch) }
        finally { timing.decoded(started, System.nanoTime(), batch.size / CODE_GROUPS) }
    }

    suspend fun prewarmWaveform(checkActive: suspend () -> Unit) {
        if (prepareWaveformForPlayback(checkActive)) return
        if (residentWaveformRoute == null) openManagedGpuWaveform()
    }

    internal suspend fun prepareWaveformForPlayback(checkActive: suspend () -> Unit): Boolean {
        val stateful = prepareStatefulWaveform(checkActive)
        check(stateful || !usesRealtime || realtimeFullFallback) { "Qwen3-TTS 高速版の逐次デコーダーを読み込めません" }
        return stateful
    }

    suspend fun prepareStatefulWaveform(checkActive: suspend () -> Unit): Boolean {
        val models = statefulWaveformBundle
        val directWaveform = realtimeAssets?.waveform
        if (models == null && directWaveform == null) return false
        if (statefulWaveform != null) return true
        if (statefulWaveformUnavailable || realtimeFullFallback) return false
        return try {
            if (directWaveform == null && !checkNotNull(models).hasStatefulWaveform()) {
                statefulWaveformUnavailable = true
                return false
            }
            gpuWaveform?.close()
            gpuWaveform = null
            speechDecoder?.close()
            speechDecoder = null
            statefulWaveform = measurePreparation("stateful_waveform_open") {
                val gpu = realtimeAssets?.gpuWaveform
                when {
                    gpu != null -> gpu.open(checkActive)
                    directWaveform != null -> cpuStreamingWaveform(
                        LamiQwenStatefulWaveform.open(directWaveform, checkActive, threads = realtimeWaveformThreads))
                    else -> checkNotNull(models).openStatefulWaveform(checkActive)?.let(::cpuStreamingWaveform)
                }
            }
            if (statefulWaveform != null) Log.i(TAG, "Stateful waveform decoder selected")
            statefulWaveform != null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            disableStatefulWaveform(failure)
            false
        } catch (failure: LinkageError) {
            disableStatefulWaveform(failure)
            false
        }
    }

    private fun cpuStreamingWaveform(decoder: LamiQwenStatefulWaveform): LamiQwenStreamingWaveform =
        object : LamiQwenStreamingWaveform {
            override val precision = decoder.precision
            override val backend = "executorch_cpu"
            override fun reset() = decoder.reset()
            override fun append(codes: LongArray) = decoder.append(codes)
            override fun close() = decoder.close()
        }

    suspend fun synthesize(text: String, checkActive: suspend () -> Unit): FloatArray {
        if (realtimeAssets?.gpuWaveform != null) {
            val pieces = mutableListOf<FloatArray>()
            streamSynthesis(text, checkActive, allowPartialPlayback = false) { pieces += it }
            checkActive()
            val samples = FloatArray(pieces.sumOf { it.size })
            var offset = 0
            for (piece in pieces) {
                piece.copyInto(samples, offset)
                offset += piece.size
            }
            return samples
        }
        val codes = generateAudioCodes(text, checkActive = checkActive)
        checkActive()
        return decodePlaybackPcm(codes).also { checkActive() }
    }

    suspend fun streamSynthesis(
        text: String,
        checkActive: suspend () -> Unit,
        allowPartialPlayback: Boolean,
        playbackLeadSamples: Int = 0,
        emit: suspend (FloatArray) -> Unit,
    ) {
        val stateful = prepareWaveformForPlayback(checkActive)
        if (!stateful && !usesRealtime) {
            emit(synthesize(text, checkActive))
            return
        }
        if (stateful && usesRealtime && realtimeSchedule == "codes_first") {
            streamCodesFirstSynthesis(text, checkActive, allowPartialPlayback, emit)
            return
        }
        val earlyPcmConfig = when {
            usesRealtime -> QwenEarlyPcmConfig(reserveMillis = 1_280)
            qwenEarlyPcmEnabled() -> QwenEarlyPcmConfig()
            else -> null
        }
        if (earlyPcmConfig != null && (allowPartialPlayback || !stateful)) {
            streamEarlySynthesis(text, checkActive, playbackLeadSamples, earlyPcmConfig, emit)
        } else {
            streamGeneratedSynthesis(checkActive, allowPartialPlayback, emit, playbackLeadSamples = playbackLeadSamples) { batches ->
                generateAudioCodesInBatches(text, checkNotNull(statefulWaveform).firstBatchFrames,
                    STATEFUL_BATCH_FRAMES, checkActive, batches)
            }
        }
    }

    private class CodecPipelineWork(val text: String) {
        val timing = CompletableDeferred<RealtimeTiming>()
    }

    /** Keeps the codec owner ahead of the waveform tail without resetting a decoder in use. */
    internal suspend fun streamPipelinedSynthesis(
        texts: Flow<String>,
        checkActive: suspend () -> Unit,
        emit: suspend (FloatArray) -> Unit,
    ) {
        check(supportsCodecPipeline)
        prepareWaveformForPlayback(checkActive)
        streamQwenCodecPipeline(
            inputs = texts.map { CodecPipelineWork(it) },
            generate = { _, work, batches ->
                val timing = beginRealtimeTiming()
                work.timing.complete(timing)
                generateAudioCodesInOwnedBatches(work.text, 8, 8, checkActive, timing, batches)
                Unit
            },
            consume = { _, work, feed ->
                val timing = work.timing.await()
                streamEarlySynthesis(work.text, checkActive, 0,
                    QwenEarlyPcmConfig(reserveMillis = 1_280), emit,
                    codecFeed = feed, ownedTiming = timing)
            },
            checkActive = checkActive,
        )
    }

    private suspend fun streamCodesFirstSynthesis(
        text: String,
        checkActive: suspend () -> Unit,
        allowPartialPlayback: Boolean,
        emit: suspend (FloatArray) -> Unit,
    ) {
        val decoder = checkNotNull(statefulWaveform)
        val trace = currentCoroutineContext()[LiveConversationTtsTrace]
        var firstBatch = true
        val report = streamQwenCodesFirstPcm(
            checkActive = checkActive,
            generate = { batches ->
                generateAudioCodesInBatches(text, 8, 8, checkActive, batches)
                Unit
            },
            resetDecoder = decoder::reset,
            decodeBatch = { batch ->
                if (firstBatch) trace?.mark("qwen_waveform_decode_start")
                timedStatefulDecode(decoder, batch).also { samples ->
                    decodedWaveformSamples.addAndGet(samples.size.toLong())
                    if (firstBatch && samples.isNotEmpty()) {
                        trace?.mark("qwen_first_decoded_pcm")
                        firstBatch = false
                    }
                }
            },
            emit = { samples ->
                val timing = activeRealtimeTiming
                if (timing != null && timing.firstEmitNs == 0L) timing.firstEmitNs = System.nanoTime()
                emit(samples)
                timing?.lastEmitReturnedNs = System.nanoTime()
            },
            allowPartialPlayback = allowPartialPlayback,
        )
        decoder.finish()
        activeRealtimeTiming?.codesFirstReport = report
    }

    private suspend fun streamEarlySynthesis(
        text: String,
        checkActive: suspend () -> Unit,
        playbackLeadSamples: Int,
        config: QwenEarlyPcmConfig,
        emit: suspend (FloatArray) -> Unit,
        codecFeed: QwenCodecSegmentFeed? = null,
        ownedTiming: RealtimeTiming? = null,
    ) {
        require(config.sampleRate == LamiPcmContract.SAMPLE_RATE &&
            config.samplesPerFrame == LamiQwenBundleContract.SAMPLES_PER_FRAME &&
            config.codeGroups == CODE_GROUPS &&
            config.maxStatefulFrames == LamiQwenStatefulWaveform.MAX_FRAMES)
        val decoder = statefulWaveform
        check(decoder != null || realtimeFullFallback) { "Qwen3-TTS 高速版の逐次デコーダーを読み込めません" }
        val trace = currentCoroutineContext()[LiveConversationTtsTrace]
        var firstBatch = true
        val report = streamQwenEarlyPcm(
            config = config,
            checkActive = checkActive,
            generate = { batches ->
                if (codecFeed != null) codecFeed.forward(batches)
                else {
                    val batchFrames = if (usesRealtime) 8 else FIRST_STATEFUL_BATCH_FRAMES
                    generateAudioCodesInBatches(text, batchFrames, batchFrames, checkActive, batches)
                }
            },
            resetDecoder = { decoder?.reset() },
            decodeBatch = decoder?.let { waveform ->
                { batch: LongArray ->
                    if (firstBatch) trace?.mark("qwen_waveform_decode_start")
                    timedStatefulDecode(waveform, batch,
                        ownedTiming ?: if (usesRealtime) activeRealtimeTiming else null).also { samples ->
                        if (usesRealtime) decodedWaveformSamples.addAndGet(samples.size.toLong())
                        if (firstBatch && samples.isNotEmpty()) {
                            trace?.mark("qwen_first_decoded_pcm")
                            firstBatch = false
                        }
                    }
                }
            },
            decodeFull = ::decodeFallbackPcm,
            emit = { samples ->
                val timing = ownedTiming ?: if (usesRealtime) activeRealtimeTiming else null
                if (timing != null && timing.firstEmitNs == 0L) timing.firstEmitNs = System.nanoTime()
                emit(samples)
                timing?.lastEmitReturnedNs = System.nanoTime()
            },
            finishDecoder = { decoder?.finish() },
            readyAfterEos = { total, buffered ->
                qwenPcmReadyForPlayback(total, buffered, true, playbackLeadSamples)
            },
            onDecoderFailure = ::disableStatefulWaveform,
            onEarlyStart = { trace?.mark("qwen_early_pcm_start") },
            generationStartedNanos = ownedTiming?.startedNs,
            producedNanos = { codecFeed?.lastBatchProducedNanos ?: System.nanoTime() },
            producerEosNanos = { ownedTiming?.eosNs?.takeIf { it != 0L } },
        )
        Log.i("LamiQwenEarlyPcm", "early_pcm before_eos=${report.startedBeforeEos} " +
            "first_emit_ms=${report.firstEmitMillis} emitted_samples=${report.emittedSamples} " +
            "full_decoder_offset=${report.fullDecoderOffsetSamples}")
    }

    internal suspend fun tryStreamPairedSynthesis(
        texts: List<String>, checkActive: suspend () -> Unit, emit: suspend (FloatArray) -> Unit,
    ): Boolean {
        if (!BuildConfig.DEBUG || !Log.isLoggable(PAIR_TAG, Log.DEBUG) || pairedPredictorBundle == null ||
            pairedPredictorUnavailable || statefulWaveform == null || texts.size != 2
        ) return false

        val prepared = try {
            requirePairedPredictor(checkActive)
            preparePairedPcm(texts, checkActive)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            disablePairedPredictor(failure)
            return false
        } catch (failure: LinkageError) {
            disablePairedPredictor(failure)
            return false
        }
        // Only delivery can call the sink. A failure after delivery begins must not replay this group.
        for (samples in prepared) {
            checkActive()
            emit(samples)
        }
        return true
    }

    internal suspend fun tryStreamOverlappedSynthesis(
        texts: List<String>, checkActive: suspend () -> Unit, releaseEachLane: Boolean = false,
        emit: suspend (FloatArray) -> Unit,
    ): Boolean {
        if (!supportsStageOverlap || statefulWaveform == null || texts.size != 2) return false
        if (releaseEachLane) return streamOverlappedLanes(texts, checkActive, emit)
        val prepared = try {
            prepareTwoLanePcm(checkActive) { feeds ->
                val result = generateOverlappedAudioCodes(texts, checkActive, feeds)
                Log.i(OVERLAP_TAG, "qwen_stage_overlap status=used overlap_ms=${result.overlapNanos / 1_000_000}")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            disableStageOverlap(failure)
            return false
        } catch (failure: LinkageError) {
            disableStageOverlap(failure)
            return false
        }
        for (samples in prepared) {
            checkActive()
            emit(samples)
        }
        return true
    }

    private suspend fun streamOverlappedLanes(
        texts: List<String>, checkActive: suspend () -> Unit, emit: suspend (FloatArray) -> Unit,
    ): Boolean {
        val group = nextOverlapGroup++
        val retryFrom = coroutineScope {
            val feeds = List(2) { PairWaveformFeed() }
            val generation = async {
                val result = try {
                    generateOverlappedAudioCodes(texts, checkActive, feeds, group)
                } catch (cancelled: CancellationException) {
                    feeds.forEach { it.fail(cancelled) }
                    throw cancelled
                }
                if (result.codes.size == texts.size) {
                    Log.i(OVERLAP_TAG, "qwen_stage_overlap status=used overlap_ms=${result.overlapNanos / 1_000_000}")
                }
            }
            for ((lane, feed) in feeds.withIndex()) {
                val prepared = try {
                    prepareLanePcm(lane, feed, checkActive)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    disableStageOverlap(failure)
                    generation.cancelAndJoin()
                    return@coroutineScope lane
                } catch (failure: LinkageError) {
                    disableStageOverlap(failure)
                    generation.cancelAndJoin()
                    return@coroutineScope lane
                }
                val count = prepared.sumOf { it.size }
                logLane(group, lane, "pcm_ready", count)
                checkActive()
                logLane(group, lane, "release_start", count)
                // A sink failure can leave samples from this lane queued. Propagate it to the caller.
                for (samples in prepared) {
                    checkActive()
                    emit(samples)
                }
                logLane(group, lane, "release_end", count)
            }
            generation.await()
            texts.size
        }
        if (retryFrom == 0) return false
        for (lane in retryFrom until texts.size) {
            streamSynthesis(texts[lane], checkActive, allowPartialPlayback = true, emit = emit)
        }
        return true
    }

    private fun logLane(group: Long, lane: Int, stage: String, samples: Int) {
        Log.i(LANE_DELIVERY_TAG, "qwen_lane group=$group lane=$lane stage=$stage " +
            "elapsed_ns=${SystemClock.elapsedRealtimeNanos()} samples=$samples")
    }

    private fun disableStageOverlap(failure: Throwable) {
        overlapUnavailable = true
        Log.w(OVERLAP_TAG, "qwen_stage_overlap status=fallback reason=${failure.javaClass.simpleName}")
    }

    private suspend fun preparePairedPcm(texts: List<String>, checkActive: suspend () -> Unit): List<FloatArray> =
        prepareTwoLanePcm(checkActive) { feeds ->
            val result = generatePairedCodes(
                texts,
                checkActive,
                onFrame = { lane, frames -> feeds[lane].offer(frames) },
                onEos = { lane, frames, codes -> feeds[lane].finish(frames, codes) },
            )
            Log.i(PAIR_TAG, "qwen_pair_predictor status=used paired_frames=${result.pairedFrames} single_frames=${result.singleFrames}")
        }

    private suspend fun prepareTwoLanePcm(
        checkActive: suspend () -> Unit,
        generate: suspend (List<PairWaveformFeed>) -> Unit,
    ): List<FloatArray> =
        coroutineScope {
            val feeds = List(2) { PairWaveformFeed() }
            val waveforms = async(Dispatchers.Default) {
                val samples = mutableListOf<FloatArray>()
                for ((lane, feed) in feeds.withIndex()) {
                    samples += prepareLanePcm(lane, feed, checkActive)
                }
                samples
            }
            generate(feeds)
            val samples = waveforms.await()
            checkActive()
            samples
        }

    private suspend fun prepareLanePcm(
        lane: Int, feed: PairWaveformFeed, checkActive: suspend () -> Unit,
    ): List<FloatArray> {
        checkActive()
        if (lane != 0 && !prepareStatefulWaveform(checkActive)) {
            val codes = feed.codes.await()
            checkActive()
            return listOf(decodePlaybackPcm(codes))
        }
        val samples = mutableListOf<FloatArray>()
        streamGeneratedSynthesis(
            checkActive,
            allowPartialPlayback = false,
            emit = { samples += it },
            waveformStartStage = if (lane == 0) "qwen_waveform_decode_start" else "qwen_pair_secondary_waveform_start",
        ) { send ->
            for (batch in feed.batches) send(batch)
            feed.codes.await()
        }
        return samples
    }

    private inner class PairWaveformFeed {
        // Capacity covers all codec batches from one Talker lane, including its final partial batch.
        // The secondary lane can fill its feed before the single waveform decoder finishes the primary.
        val batches = Channel<LongArray>(PAIRED_BATCH_CAPACITY)
        val codes = CompletableDeferred<LongArray>()
        private var offset = 0

        fun offer(frames: List<LongArray>) {
            val target = if (offset == 0) FIRST_STATEFUL_BATCH_FRAMES else STATEFUL_BATCH_FRAMES
            if (frames.size - offset == target) enqueue(frames)
        }

        fun finish(frames: List<LongArray>, completeCodes: LongArray) {
            if (frames.size > offset) enqueue(frames)
            codes.complete(completeCodes)
            batches.close()
        }

        fun fail(failure: Throwable) {
            codes.completeExceptionally(failure)
            batches.close(failure)
        }

        private fun enqueue(frames: List<LongArray>) {
            batches.trySend(packCodes(frames.subList(offset, frames.size))).getOrThrow()
            offset = frames.size
        }
    }

    private fun disablePairedPredictor(failure: Throwable) {
        pairedPredictorUnavailable = true
        val previous = pairedPredictor
        pairedPredictor = null
        if (previous != null) runCatching { previous.close() }
        Log.w(PAIR_TAG, "qwen_pair_predictor status=fallback reason=${failure.javaClass.simpleName}")
    }

    private suspend fun streamGeneratedSynthesis(
        checkActive: suspend () -> Unit,
        allowPartialPlayback: Boolean,
        emit: suspend (FloatArray) -> Unit,
        waveformStartStage: String = "qwen_waveform_decode_start",
        playbackLeadSamples: Int = 0,
        generate: suspend (suspend (LongArray) -> Unit) -> LongArray,
    ) {
        val decoder = checkNotNull(statefulWaveform)
        val trace = currentCoroutineContext()[LiveConversationTtsTrace]
        val fallbackCodes = coroutineScope {
            val batches = Channel<LongArray>(STATEFUL_BATCH_CAPACITY)
            val pcm = Channel<FloatArray>(STATEFUL_BATCH_CAPACITY)
            val waveform = async(Dispatchers.Default) {
                try {
                    decoder.reset()
                    var firstBatch = true
                    for (batch in batches) {
                        checkActive()
                        if (firstBatch) trace?.mark(waveformStartStage)
                        val samples = timedStatefulDecode(decoder, batch)
                        if (firstBatch && samples.isNotEmpty()) {
                            trace?.mark("qwen_first_decoded_pcm")
                            firstBatch = false
                        }
                        pcm.send(samples)
                    }
                    decoder.finish()
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    failure
                } catch (failure: LinkageError) {
                    failure
                } finally {
                    pcm.close()
                }
            }
            var offeredFrames = 0
            val codes = try {
                generate { batch ->
                    offeredFrames += batch.size / CODE_GROUPS
                    if (offeredFrames <= LamiQwenStatefulWaveform.MAX_FRAMES) batches.send(batch)
                }
            } finally {
                batches.close()
            }
            if (offeredFrames > LamiQwenStatefulWaveform.MAX_FRAMES) {
                waveform.cancelAndJoin()
                Log.i(TAG, "Utterance exceeds the streaming waveform capacity; using the full decoder")
                return@coroutineScope codes
            }

            // EOS confirms the decoder can finish this utterance before any PCM is released.
            // Include any preceding segment held by the caller in the playback headroom.
            // Cover decoding the remaining PCM at half playback speed, plus one second.
            val totalSamples = offeredFrames * LamiQwenBundleContract.SAMPLES_PER_FRAME
            val buffered = mutableListOf<FloatArray>()
            var bufferedSamples = 0
            var started = false
            for (samples in pcm) {
                checkActive()
                if (started) {
                    emit(samples)
                } else {
                    buffered += samples
                    bufferedSamples += samples.size
                    val safeToStart = qwenPcmReadyForPlayback(
                        totalSamples, bufferedSamples, allowPartialPlayback, playbackLeadSamples,
                    )
                    if (safeToStart && buffered.any { part -> part.any { kotlin.math.abs(it) > 0.00001f } }) {
                        started = true
                        buffered.forEach { emit(it) }
                        buffered.clear()
                    }
                }
            }
            val failure = waveform.await()
            if (failure != null) {
                disableStatefulWaveform(failure)
                if (started) throw failure
            } else if (!started) {
                disableStatefulWaveform(IllegalStateException("Qwen3-TTS の逐次波形デコーダーが無音を返しました"))
            }
            if (started) null else codes
        }
        if (fallbackCodes != null) {
            checkActive()
            val samples = decodeFallbackPcm(fallbackCodes)
            checkActive()
            emit(samples)
        }
    }

    private suspend fun decodeFallbackPcm(codes: LongArray): FloatArray {
        if (usesRealtime) fullDecoderFallbacks.incrementAndGet()
        currentCoroutineContext()[LiveConversationTtsTrace]?.mark("qwen_waveform_fallback")
        return decodePlaybackPcm(codes).also {
            // Keep the full decoder for subsequent realtime CPU segments after a successful fallback.
            if (usesRealtime) realtimeFullFallback = true
        }
    }

    private suspend fun decodePlaybackPcm(codes: LongArray): FloatArray {
        val trace = currentCoroutineContext()[LiveConversationTtsTrace]
        trace?.mark("qwen_waveform_decode_start")
        return decodeAudioCodes(codes).also { samples ->
            if (samples.isNotEmpty()) trace?.mark("qwen_first_decoded_pcm")
        }
    }

    private fun disableStatefulWaveform(failure: Throwable) {
        statefulWaveformUnavailable = true
        closeStatefulWaveform()
        Log.w(TAG, "Streaming waveform unavailable", failure)
    }

    private fun closeStatefulWaveform() {
        val decoder = statefulWaveform
        statefulWaveform = null
        if (decoder != null) runCatching { decoder.close() }
    }

    internal suspend fun generateAudioCodes(
        text: String,
        onPrefillFinished: (() -> Unit)? = null,
        onCodeTiming: ((talkerNanos: Long, predictorNanos: Long) -> Unit)? = null,
        onPredictorTiming: ((LamiQwenPredictorTiming) -> Unit)? = null,
        checkActive: suspend () -> Unit,
    ): LongArray {
        return packCodes(generateCodes(text, onPrefillFinished, onCodeTiming, onPredictorTiming, checkActive))
    }

    internal suspend fun generateAudioCodesInBatches(
        text: String,
        firstBatchFrames: Int,
        batchFrames: Int,
        checkActive: suspend () -> Unit,
        emit: suspend (LongArray) -> Unit,
    ): LongArray = generateAudioCodesInOwnedBatches(
        text, firstBatchFrames, batchFrames, checkActive,
        if (usesRealtime) beginRealtimeTiming() else null, emit,
    )

    private suspend fun generateAudioCodesInOwnedBatches(
        text: String,
        firstBatchFrames: Int,
        batchFrames: Int,
        checkActive: suspend () -> Unit,
        timing: RealtimeTiming?,
        emit: suspend (LongArray) -> Unit,
    ): LongArray {
        require(firstBatchFrames > 0 && batchFrames > 0)
        var emitted = 0
        val onPrefill: (() -> Unit)? = if (usesRealtime) {
            { timing?.prefillEndNs = System.nanoTime() }
        } else null
        val onCodeTiming: ((Long, Long) -> Unit)? = if (usesRealtime) {
            { talker, predictor -> timing?.apply {
                talkerBusyNs = talker
                predictorBusyNs = predictor
            }; Unit }
        } else null
        val onPredictorTiming: ((LamiQwenPredictorTiming) -> Unit)? = if (usesRealtime) {
            { parts -> timing?.apply {
                predictorForwardNs = parts.forwardNanos
                predictorHeadNs = parts.headNanos
                predictorSampleNs = parts.sampleNanos
                predictorEmbeddingNs = parts.embeddingNanos
            }; Unit }
        } else null
        val frames = generateCodes(text, onPrefill, onCodeTiming, onPredictorTiming, checkActive,
            timingOverride = timing) { prefix ->
            val target = if (emitted == 0) firstBatchFrames else batchFrames
            if (prefix.size - emitted == target) {
                emit(packCodes(prefix.subList(emitted, prefix.size)))
                emitted = prefix.size
            }
        }
        if (emitted < frames.size) emit(packCodes(frames.subList(emitted, frames.size)))
        if (usesRealtime) timing?.codesReturnedNs = System.nanoTime()
        return packCodes(frames)
    }

    internal suspend fun generatePairedAudioCodes(
        texts: List<String>, checkActive: suspend () -> Unit,
    ): LamiQwenPairedCodes = generatePairedCodes(texts, checkActive)

    internal suspend fun generateOverlappedAudioCodes(
        texts: List<String>, checkActive: suspend () -> Unit,
    ): LamiQwenOverlappedCodes = generateOverlappedAudioCodes(texts, checkActive, null)

    private suspend fun generateOverlappedAudioCodes(
        texts: List<String>, checkActive: suspend () -> Unit, feeds: List<PairWaveformFeed>?,
        releaseGroup: Long? = null,
    ): LamiQwenOverlappedCodes = coroutineScope {
        require(texts.size == 2 && usesBf16Predictor && main is LamiQwenLiteRtTalker)
        val schedule = StageOverlap()
        val lanes = texts.mapIndexed { lane, text ->
            async(Dispatchers.Default) {
                try {
                    val frames = generateCodes(text, null, null, null, checkActive, schedule, lane) {
                        feeds?.get(lane)?.offer(it)
                    }
                    val codes = packCodes(frames)
                    if (releaseGroup != null) {
                        logLane(releaseGroup, lane, "codec_eos", frames.size * LamiQwenBundleContract.SAMPLES_PER_FRAME)
                    }
                    feeds?.get(lane)?.finish(frames, codes)
                    codes
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (releaseGroup == null) throw failure
                    checkNotNull(feeds)[lane].fail(failure)
                    null
                } catch (failure: LinkageError) {
                    if (releaseGroup == null) throw failure
                    checkNotNull(feeds)[lane].fail(failure)
                    null
                }
            }
        }
        LamiQwenOverlappedCodes(lanes.awaitAll().filterNotNull(), schedule.overlapNanos)
    }

    private class StageOverlap {
        private val talker = Mutex()
        private val predictor = Mutex()
        private var talkerRunning = false
        private var predictorRunning = false
        private var overlapStarted = 0L
        var overlapNanos = 0L
            private set

        suspend fun <T> talker(work: suspend () -> T): T = talker.withLock {
            measure(Stage.TALKER, work)
        }

        suspend fun <T> predictor(work: suspend () -> T): T = predictor.withLock {
            measure(Stage.PREDICTOR, work)
        }

        private suspend fun <T> measure(stage: Stage, work: suspend () -> T): T {
            mark(stage, running = true)
            try {
                return work()
            } finally {
                mark(stage, running = false)
            }
        }

        @Synchronized
        private fun mark(stage: Stage, running: Boolean) {
            val wasOverlapping = talkerRunning && predictorRunning
            when (stage) {
                Stage.TALKER -> talkerRunning = running
                Stage.PREDICTOR -> predictorRunning = running
            }
            val overlapping = talkerRunning && predictorRunning
            if (overlapping && !wasOverlapping) overlapStarted = System.nanoTime()
            if (!overlapping && wasOverlapping) overlapNanos += System.nanoTime() - overlapStarted
        }

        private enum class Stage { TALKER, PREDICTOR }
    }

    private suspend fun requirePairedPredictor(checkActive: suspend () -> Unit): LamiQwenBf16PairStage {
        check(!pairedPredictorUnavailable && main is LamiQwenLiteRtTalker)
        pairedPredictor?.let { return it }
        val model = checkNotNull(pairedPredictorBundle?.verifiedBf16PairPredictor(checkActive)) {
            "The pinned two-lane BF16 Code Predictor is unavailable"
        }
        checkActive()
        return LamiQwenBf16PairStage.open(model, bundle.manifest).also { pairedPredictor = it }
    }

    private class PairLane(val index: Int, val prepared: LamiVoiceTextContext, var hidden: FloatArray) {
        val frames = mutableListOf<LongArray>()
        val sampler = LamiVoiceCodecSampler()
        val seen = mutableSetOf<Int>()
        var completedCodes: LongArray? = null
    }

    private class PairFrame(val lane: PairLane, token: Int, val first: FloatArray, val position: Int) {
        val codes = LongArray(CODE_GROUPS).apply { this[0] = token.toLong() }
        val sum = first.copyOf()
    }

    private suspend fun generatePairedCodes(
        texts: List<String>,
        checkActive: suspend () -> Unit,
        onFrame: ((Int, List<LongArray>) -> Unit)? = null,
        onEos: ((Int, List<LongArray>, LongArray) -> Unit)? = null,
    ): LamiQwenPairedCodes {
        require(texts.size == 2)
        val paired = requirePairedPredictor(checkActive)
        val talker = main as LamiQwenLiteRtTalker
        suspend fun talkerStep(lane: Int, input: FloatArray, position: Int): FloatArray {
            if (lane == 0) return talker.step(input, position, checkActive)
            checkActive()
            val hidden = talker.stepSecondary(input, position)
            checkActive()
            require(hidden.size == WIDTH && hidden.all(Float::isFinite))
            return hidden
        }

        val trace = currentCoroutineContext()[LiveConversationTtsTrace]
        trace?.mark("qwen_frontend_start")
        val prepared = texts.map { frontend.prepare(it, LamiQwenBundleContract.MAIN_CAPACITY) }
        talker.reset()
        talker.resetSecondary()
        trace?.mark("qwen_prefill_start")
        val lanes = prepared.mapIndexed { lane, context ->
            var hidden = FloatArray(WIDTH)
            context.prefill.forEachIndexed { position, input -> hidden = talkerStep(lane, input, position) }
            PairLane(lane, context, hidden)
        }
        trace?.mark("qwen_prefill_end")

        var pairedFrames = 0
        var singleFrames = 0
        generateQwenCodecFrames(
            budgets = lanes.map { QwenCodecFrameBudget(it.prepared.prefill.size, LamiQwenBundleContract.MAIN_CAPACITY) },
            checkActive = checkActive,
            sampleToken = { index, frame ->
                val lane = lanes[index]
                val allowed = if (frame >= 2) codecWithEos else codecAllowed
                lane.sampler.choose(head.logits(lane.hidden), allowed, lane.seen)
            },
            onEos = { index ->
                val lane = lanes[index]
                val codes = packCodes(lane.frames)
                lane.completedCodes = codes
                trace?.mark(if (index == 0) "qwen_codec_eos" else "qwen_second_codec_eos")
                onEos?.invoke(index, lane.frames, codes)
            },
            onFrameLimit = { error("Qwen3-TTS が区間内で音声合成を完了できませんでした") },
        ) { requests ->
            val pending = requests.map { (index, token, position) ->
                val lane = lanes[index]
                lane.seen += token
                PairFrame(lane, token, embedding.row(token), position)
            }
            if (pending.size == 2) pairedFrames++ else singleFrames++
            predictPairFrames(pending, paired, checkActive)
            for (frame in pending) {
                val lane = frame.lane
                lane.frames += frame.codes
                if (lane.index == 0 && lane.frames.size == 1) trace?.mark("qwen_first_codec_frame")
                onFrame?.invoke(lane.index, lane.frames)
                for (column in frame.sum.indices) frame.sum[column] += lane.prepared.pad[column]
                lane.hidden = talkerStep(lane.index, frame.sum, frame.position)
            }
        }
        checkActive()
        return LamiQwenPairedCodes(lanes.map { checkNotNull(it.completedCodes) }, pairedFrames, singleFrames)
    }

    private suspend fun predictPairFrames(
        frames: List<PairFrame>, paired: LamiQwenBf16PairStage, checkActive: suspend () -> Unit,
    ) {
        var hidden = if (frames.size == 2) {
            paired.reset()
            paired.step(frames.map { it.lane.hidden }, 0, checkActive)
            paired.step(frames.map { it.first }, 1, checkActive)
        } else {
            val frame = frames.single()
            listOf(predictor.startFrame(frame.lane.hidden, frame.first, checkActive))
        }
        for (group in predictorHeads.indices) {
            val next = frames.mapIndexed { index, frame ->
                checkActive()
                val logits = predictorHeads[group].logits(hidden[index], parallelHeadStage)
                val code = frame.lane.sampler.choose(logits, codecAllowed)
                frame.codes[group + 1] = code.toLong()
                predictorEmbeddings[group].row(code).also { embedding ->
                    for (column in frame.sum.indices) frame.sum[column] += embedding[column]
                }
            }
            val position = group + 2
            hidden = when {
                group == predictorHeads.lastIndex -> break
                group == predictorHeads.lastIndex - 1 && frames.size == 2 -> paired.lastStep(next, position, checkActive)
                group == predictorHeads.lastIndex - 1 -> listOf(predictor.lastStep(next.single(), position, checkActive))
                frames.size == 2 -> paired.step(next, position, checkActive)
                else -> listOf(predictor.step(next.single(), position, checkActive))
            }
        }
    }

    internal suspend fun streamSpeechPrefix(text: String, checkActive: suspend () -> Unit, emit: suspend (FloatArray) -> Unit) {
        var previous = FloatArray(0)
        suspend fun sendPrefix(frames: List<LongArray>) {
            val samples = decodeAudioCodes(packCodes(frames))
            checkActive()
            for (index in previous.indices) {
                check(kotlin.math.abs(samples[index] - previous[index]) <= 1e-5f) { "Qwen の音声区間が連続していません" }
            }
            val tail = samples.copyOfRange(previous.size, samples.size)
            if (tail.isNotEmpty()) emit(tail)
            previous = samples
        }
        // Decode a single early prefix. The existing causal decoder then decodes the
        // complete codes once, avoiding repeatedly decoding a growing prefix.
        val frames = generateCodes(text, null, null, null, checkActive) { prefix ->
            if (prefix.size == FIRST_STREAM_FRAMES) sendPrefix(prefix)
        }
        if (frames.size * LamiQwenBundleContract.SAMPLES_PER_FRAME > previous.size) sendPrefix(frames)
    }

    private fun packCodes(frames: List<LongArray>): LongArray = LongArray(frames.size * CODE_GROUPS) { index ->
        frames[index % frames.size][index / frames.size]
    }

    internal fun decodeAudioCodes(
        codes: LongArray,
        onCpuStage: ((LamiQwenCpuWaveformStage) -> Unit)? = null,
    ): FloatArray {
        check(realtimeAssets?.gpuWaveform == null) { "GPU streaming waveform CPU fallback is disabled" }
        require(codes.size % CODE_GROUPS == 0)
        val frames = codes.size / CODE_GROUPS
        require(frames in 2..LamiQwenBundleContract.MAIN_CAPACITY)
        closeStatefulWaveform()
        if (frames <= LamiQwenGpuBundle.WAVEFORM_FRAMES) {
            val gpu = gpuWaveform ?: openManagedGpuWaveform()
            if (gpu != null) {
                try {
                    return gpu.decodeWindow(codes)
                } catch (failure: IllegalStateException) {
                    disableGpuWaveform(gpu, failure)
                } catch (failure: IllegalArgumentException) {
                    disableGpuWaveform(gpu, failure)
                }
            }
        } else if (gpuWaveform != null || openGpuWaveform != null) {
            if (openGpuWaveform != null) {
                gpuWaveform?.close()
                gpuWaveform = null
            }
            Log.i(TAG, "Waveform using ExecuTorch CPU for $frames codec frames")
        }
        check(allowCpuWaveform) { "The ExecuTorch waveform decoder is disabled" }
        val decoder = speechDecoder ?: run {
            onCpuStage?.invoke(LamiQwenCpuWaveformStage.LOAD_START)
            loadProgram(bundle, LamiQwenBundleContract.DECODER).also {
                speechDecoder = it
                onCpuStage?.invoke(LamiQwenCpuWaveformStage.LOAD_END)
            }
        }
        val input = Tensor.fromBlob(codes, longArrayOf(1, CODE_GROUPS.toLong(), frames.toLong()))
        onCpuStage?.invoke(LamiQwenCpuWaveformStage.FORWARD_START)
        val samples = decoder.forward(EValue.from(input)).single().toTensor().dataAsFloatArray
        onCpuStage?.invoke(LamiQwenCpuWaveformStage.FORWARD_END)
        require(samples.size == frames * LamiQwenBundleContract.SAMPLES_PER_FRAME) {
            "Qwen3-TTS の PCM デコーダーが予期しない長さの音声を返しました"
        }
        LamiPcmContract.validate(samples)
        return samples
    }

    private fun disableGpuWaveform(decoder: LamiQwenLiteRtDecoder, failure: Exception) {
        gpuWaveformUnavailable = true
        gpuWaveform = null
        runCatching { decoder.close() }
        Log.w(TAG, "GPU waveform failed; using ExecuTorch CPU", failure)
    }

    private fun openManagedGpuWaveform(): LamiQwenLiteRtDecoder? {
        val open = openGpuWaveform ?: return null
        if (gpuWaveformUnavailable) return null
        // Keep only the waveform decoder selected for these codes resident.
        speechDecoder?.close()
        speechDecoder = null
        return try {
            open().also {
                gpuWaveform = it
                Log.i(TAG, it.hardwareEvidence)
            }
        } catch (failure: IllegalStateException) {
            reportGpuWaveformOpenFailure(failure)
        } catch (failure: IllegalArgumentException) {
            reportGpuWaveformOpenFailure(failure)
        } catch (failure: LinkageError) {
            reportGpuWaveformOpenFailure(failure)
        }
    }

    private fun reportGpuWaveformOpenFailure(failure: Throwable): LamiQwenLiteRtDecoder? {
        gpuWaveformUnavailable = true
        Log.w(TAG, "GPU waveform could not open; using ExecuTorch CPU", failure)
        return null
    }

    private suspend fun generateCodes(
        text: String,
        onPrefillFinished: (() -> Unit)?,
        onCodeTiming: ((Long, Long) -> Unit)?,
        onPredictorTiming: ((LamiQwenPredictorTiming) -> Unit)?,
        checkActive: suspend () -> Unit,
        schedule: StageOverlap? = null,
        lane: Int = 0,
        timingOverride: RealtimeTiming? = null,
        onFrame: (suspend (List<LongArray>) -> Unit)? = null,
    ): List<LongArray> {
        val timing = timingOverride ?: if (usesRealtime) beginRealtimeTiming() else null
        val trace = if (lane == 0) currentCoroutineContext()[LiveConversationTtsTrace] else null
        val capacity = LamiQwenBundleContract.MAIN_CAPACITY
        trace?.mark("qwen_frontend_start")
        val prepared = frontend.prepare(text, capacity)
        if (usesRealtime) {
            lastAttemptFrames.set(0)
            lastAttemptCodes = LongArray(128 * CODE_GROUPS)
            lastAttemptStatus = "generating"
            lastAttemptTokenIds = prepared.tokenIds.copyOf()
            lastAttemptFirstHidden = FloatArray(0)
            lastAttemptFirstLogits = FloatArray(0)
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = ByteBuffer.allocate(WIDTH * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            for (input in prepared.prefill) {
                bytes.clear()
                input.forEach { bytes.putInt(it.toRawBits()) }
                digest.update(bytes.array())
            }
            lastAttemptPrefillSha = digest.digest().joinToString("") { "%02x".format(it) }
        }
        timing?.frontendEndNs = System.nanoTime()
        if (lane == 0) main.reset() else (main as LamiQwenLiteRtTalker).resetSecondary()
        suspend fun talkerStep(input: FloatArray, position: Int): FloatArray {
            if (schedule == null) return main.step(input, position, checkActive)
            return schedule.talker {
                if (lane == 0) {
                    main.step(input, position, checkActive)
                } else {
                    checkActive()
                    val hidden = (main as LamiQwenLiteRtTalker).stepSecondary(input, position)
                    checkActive()
                    require(hidden.size == WIDTH && hidden.all(Float::isFinite))
                    hidden
                }
            }
        }
        var talkerNanos = 0L
        var predictorNanos = 0L
        var forwardNanos = 0L
        var headNanos = 0L
        var sampleNanos = 0L
        var embeddingNanos = 0L
        var stageStarted = if (onCodeTiming == null) 0L else System.nanoTime()
        var hidden = FloatArray(WIDTH)
        trace?.mark("qwen_prefill_start")
        val reuse = (main as? LamiQwenAdaptiveTalker)?.preparePrefill(prepared.prefill)
        if (reuse != null) hidden = reuse.hidden
        for (position in (reuse?.frames ?: 0) until prepared.prefill.size) {
            hidden = talkerStep(prepared.prefill[position], position)
        }
        trace?.mark("qwen_prefill_end")
        if (onCodeTiming != null) talkerNanos += System.nanoTime() - stageStarted
        onPrefillFinished?.invoke()

        val frames = mutableListOf<LongArray>()
        val sampler = LamiVoiceCodecSampler(topK = if (usesRealtime) realtimeSamplerTopK else 50)
        val seen = mutableSetOf<Int>()
        val maxAudioFrames = if (usesRealtime) REALTIME_MAX_CODEC_FRAMES else capacity
        generateQwenCodecFrames(
            budgets = listOf(QwenCodecFrameBudget(prepared.prefill.size, capacity, maxAudioFrames)),
            checkActive = checkActive,
            sampleToken = { _, frame ->
                stageStarted = if (onCodeTiming == null) 0L else System.nanoTime()
                val allowed = if (frame >= 2) codecWithEos else codecAllowed
                val mainLogits = head.logits(hidden)
                if (usesRealtime && frame == 0) {
                    lastAttemptFirstHidden = hidden.copyOf()
                    lastAttemptFirstLogits = mainLogits.copyOf()
                }
                val token = sampler.choose(mainLogits, allowed, seen)
                if (onCodeTiming != null) talkerNanos += System.nanoTime() - stageStarted
                token
            },
            onEos = {
                timing?.eosNs = System.nanoTime()
                trace?.mark("qwen_codec_eos")
                if (usesRealtime) {
                    lastAttemptStatus = "eos"
                    completedSegments.incrementAndGet()
                    completedCodecFrames.addAndGet(frames.size.toLong())
                    Log.i(TAG, "qwen_realtime_eos frames=${frames.size} codebooks=16 text_chars=${text.length}")
                }
                onCodeTiming?.invoke(talkerNanos, predictorNanos)
                onPredictorTiming?.invoke(LamiQwenPredictorTiming(forwardNanos, headNanos, sampleNanos, embeddingNanos))
            },
            onFrameLimit = {
                if (usesRealtime) {
                    lastAttemptStatus = "frame_limit"
                    throw QwenCodecFrameLimitException()
                }
                error("Qwen3-TTS が区間内で音声合成を完了できませんでした")
            },
        ) { pending ->
            val (_, token, position) = pending.single()
            seen += token
            val row = LongArray(CODE_GROUPS)
            row[0] = token.toLong()
            val last = embedding.row(token)
            val sum = last.copyOf()
            stageStarted = if (onCodeTiming == null) 0L else System.nanoTime()
            suspend fun predictFrame() {
                var partStarted = if (onPredictorTiming == null) 0L else System.nanoTime()
                var predictorHidden = predictor.startFrame(hidden, last, checkActive)
                var tailStarted = false
                var tailPreviousEmbedding: FloatArray? = null
                if (onPredictorTiming != null) forwardNanos += System.nanoTime() - partStarted
                for (group in predictorHeads.indices) {
                    checkActive()
                    if (onPredictorTiming != null) partStarted = System.nanoTime()
                    val logits = if (tailStarted) {
                        checkNotNull(tailStudent).nextLogits(
                            group + 1, checkNotNull(tailPreviousEmbedding), checkActive,
                        ).also {
                            if (onPredictorTiming != null) forwardNanos += System.nanoTime() - partStarted
                        }
                    } else {
                        predictorHeads[group].logits(predictorHidden, parallelHeadStage).also {
                            if (onPredictorTiming != null) headNanos += System.nanoTime() - partStarted
                        }
                    }
                    if (onPredictorTiming != null) partStarted = System.nanoTime()
                    val code = sampler.choose(logits, codecAllowed)
                    if (onPredictorTiming != null) {
                        val now = System.nanoTime()
                        sampleNanos += now - partStarted
                        partStarted = now
                    }
                    row[group + 1] = code.toLong()
                    val nextEmbedding = predictorEmbeddings[group].row(code)
                    for (column in sum.indices) sum[column] += nextEmbedding[column]
                    if (onPredictorTiming != null) {
                        val now = System.nanoTime()
                        embeddingNanos += now - partStarted
                        partStarted = now
                    }
                    var forwarded = false
                    if (tailStudent != null && group + 1 == tailStudent.keepCodebooks - 1) {
                        // This hidden predicted the sampled prefix token. Its embedding is
                        // consumed by the student, never by another full CP step.
                        tailStudent.beginFrame(hidden, predictorHidden, nextEmbedding, checkActive)
                        tailStarted = true
                        forwarded = true
                    } else if (!tailStarted && optimizePredictor &&
                        (group == predictorHeads.lastIndex - 1 ||
                            (tailStudent != null && group + 2 == tailStudent.keepCodebooks - 1))) {
                        predictorHidden = predictor.lastStep(nextEmbedding, group + 2, checkActive)
                        forwarded = true
                    } else if (!tailStarted && group < predictorHeads.lastIndex) {
                        predictorHidden = predictor.step(nextEmbedding, group + 2, checkActive)
                        forwarded = true
                    }
                    if (onPredictorTiming != null && forwarded) {
                        forwardNanos += System.nanoTime() - partStarted
                    }
                    if (tailStarted && group < predictorHeads.lastIndex) tailPreviousEmbedding = nextEmbedding
                }
            }
            if (schedule == null) predictFrame() else schedule.predictor { predictFrame() }
            if (onCodeTiming != null) predictorNanos += System.nanoTime() - stageStarted
            frames += row
            if (usesRealtime) {
                row.copyInto(lastAttemptCodes, frames.lastIndex * CODE_GROUPS)
                lastAttemptFrames.set(frames.size)
            }
            if (frames.size == 1) {
                timing?.firstCodeNs = System.nanoTime()
                trace?.mark("qwen_first_codec_frame")
            }
            onFrame?.invoke(frames)
            stageStarted = if (onCodeTiming == null) 0L else System.nanoTime()
            for (column in sum.indices) sum[column] += prepared.pad[column]
            hidden = talkerStep(sum, position)
            if (onCodeTiming != null) talkerNanos += System.nanoTime() - stageStarted
        }
        return frames
    }

    fun close() {
        closeStatefulWaveform()
        listOfNotNull(tailStudent, gpuWaveform, speechDecoder, pairedPredictor, predictor, main).forEach { runCatching { it.close() } }
        pairedPredictor = null
        gpuWaveform = null
        speechDecoder = null
    }

    companion object {
        private const val TAG = "LamiQwenTts"
        internal const val PAIR_TAG = "LamiQwenPairPredictor"
        internal const val OVERLAP_TAG = "LamiQwenStageOverlap"
        internal const val LANE_DELIVERY_TAG = "LamiQwenLaneDelivery"
        internal const val REALTIME_PREDICTOR_PROPERTY = "lami.qwen.realtime.predictor"
        internal const val REALTIME_SEGMENTATION_PROPERTY = "lami.qwen.realtime.segmentation"
        internal const val REALTIME_SCHEDULE_PROPERTY = "lami.qwen.realtime.schedule"
        private fun selectedRealtimePredictor(): String =
            (if (BuildConfig.DEBUG) System.getProperty(REALTIME_PREDICTOR_PROPERTY) else null)
                .let { it ?: "native" }.also {
                    require(it in setOf("native", "q6", "reference", "exact")) {
                        "Unknown realtime predictor selector: $it"
                    }
                }
        private val referenceVerificationDispatcher = Dispatchers.IO.limitedParallelism(1)

        suspend fun open(directory: File, checkActive: suspend () -> Unit): LamiQwenAuditionRuntime =
            open(directory, null, null, true, checkActive = checkActive)

        suspend fun open(
            directory: File,
            openTalker: (() -> LamiQwenCodeStage)?,
            openPredictor: ((JSONObject) -> LamiQwenCodeStage)?,
            loadWaveformDecoder: Boolean,
            gpuBundle: LamiQwenGpuBundle? = null,
            optimizePredictor: Boolean = gpuBundle != null,
            useDeltaPredictor: Boolean = true,
            useBatchedPredictor: Boolean = false,
            useInt8DiagnosticPredictor: Boolean = false,
            useBf16DiagnosticHeads: Boolean = false,
            diagnosticPredictorThreads: Int? = null,
            openDiagnosticPredictor: ((JSONObject) -> LamiQwenCodeStage)? = null,
            skipDiagnosticGpuWaveform: Boolean = false,
            preferBf16Predictor: Boolean = false,
            manageWaveformResidency: Boolean = false,
            allowStatefulWaveform: Boolean = false,
            realtimeAssets: LamiQwenRealtimeAssets? = null,
            checkActive: suspend () -> Unit,
        ): LamiQwenAuditionRuntime {
            require(realtimeAssets == null || (gpuBundle == null && openTalker == null && openPredictor == null &&
                !loadWaveformDecoder && optimizePredictor && !preferBf16Predictor))
            require(gpuBundle == null || (openTalker == null && openPredictor == null && !loadWaveformDecoder))
            require(!useInt8DiagnosticPredictor || (gpuBundle != null && optimizePredictor && !useBatchedPredictor))
            require(!useBf16DiagnosticHeads || (gpuBundle != null && optimizePredictor))
            require(diagnosticPredictorThreads == null || (gpuBundle != null && diagnosticPredictorThreads in 1..4))
            require(openDiagnosticPredictor == null ||
                (gpuBundle != null && optimizePredictor && !useInt8DiagnosticPredictor && !useBatchedPredictor))
            require(!skipDiagnosticGpuWaveform || gpuBundle != null)
            require(!preferBf16Predictor || (gpuBundle != null && optimizePredictor && useDeltaPredictor &&
                !useBatchedPredictor && !useInt8DiagnosticPredictor && openDiagnosticPredictor == null))
            require(!manageWaveformResidency || (gpuBundle != null && !skipDiagnosticGpuWaveform))
            require(!allowStatefulWaveform || manageWaveformResidency)
            val bundle = LamiQwenBundleContract.read(directory)
            val loaded = mutableListOf<AutoCloseable>()
            suspend fun load(name: String): Module {
                checkActive()
                return loadProgram(bundle, name).also { loaded += it }
            }
            try {
                val parallelPreparation = BuildConfig.DEBUG && Log.isLoggable("LamiQwenParallelPrep", Log.DEBUG)
                if (gpuBundle == null || !parallelPreparation) {
                    measurePreparation("reference_sha") { bundle.verify(checkActive) }
                }
                val gpuTalker = gpuBundle?.let { gpu ->
                    coroutineScope {
                        val verifyActive: suspend () -> Unit = {
                            currentCoroutineContext().ensureActive()
                            checkActive()
                        }
                        // The GPU Talker only consumes its own pinned bundle. Finish checking
                        // the reference bundle before opening any model or tensor that uses it.
                        val reference = if (!parallelPreparation) null else async(referenceVerificationDispatcher) {
                            measurePreparation("reference_sha") { bundle.verify(verifyActive) }
                        }
                        measurePreparation("gpu_sha") { gpu.verify(verifyActive) }
                        verifyActive()
                        val talker = measurePreparation("litert_talker_open") {
                            gpu.openTalker().also { loaded += it }
                        }
                        reference?.await()
                        talker
                    }
                }
                realtimeAssets?.verify(checkActive)
                val adaptiveTalker = realtimeAssets?.let {
                    LamiQwenAdaptiveTalker.open(it, bundle.manifest).also { loaded += it }
                }
                val realtimePredictor: LamiQwenCodeStage? = realtimeAssets?.let {
                    when (selectedRealtimePredictor()) {
                        "native", "q6" -> LamiQwenRealtimePredictorStage.open(it.predictor, bundle.manifest)
                        "exact" -> LamiQwenBf16Stage.open(it.predictor, bundle.manifest)
                        "reference" -> null // Load the original FP32 cache32 program below.
                        else -> error("Unsupported realtime predictor")
                    }?.also { stage -> loaded += stage }
                }
                val main = if (adaptiveTalker == null && gpuBundle == null && openTalker == null)
                    load(LamiQwenBundleContract.MAIN) else null
                val talkerCandidate = adaptiveTalker ?: gpuTalker ?: openTalker?.invoke()?.also { loaded += it }
                val int8 = if (useInt8DiagnosticPredictor) {
                    val model = requireNotNull(gpuBundle).verifiedInt8DiagnosticPredictor(checkActive)
                    checkActive()
                    loadProgram(model, diagnosticPredictorThreads).also { loaded += it }
                } else null
                val bf16 = if (preferBf16Predictor) {
                    openBf16Predictor(checkNotNull(gpuBundle), bundle.manifest, checkActive)?.also { loaded += it }
                } else null
                val predictorBundle = gpuBundle?.takeIf {
                    openDiagnosticPredictor == null && int8 == null && bf16 == null && optimizePredictor && useDeltaPredictor
                }
                val batched = if (useBatchedPredictor) predictorBundle?.let {
                    loadDeltaPredictor(it, batched = true, diagnosticPredictorThreads, checkActive)?.also { loaded += it }
                } else null
                val delta = batched ?: predictorBundle?.let {
                    loadDeltaPredictor(it, batched = false, diagnosticPredictorThreads, checkActive)?.also { loaded += it }
                }
                val predictor = int8 ?: delta ?: if (realtimePredictor == null && bf16 == null && openPredictor == null && openDiagnosticPredictor == null) {
                    checkActive()
                    loadProgram(bundle.root.resolve(LamiQwenBundleContract.CP), diagnosticPredictorThreads).also { loaded += it }
                } else null
                val candidate = realtimePredictor ?: bf16 ?: (openDiagnosticPredictor ?: openPredictor)?.invoke(bundle.manifest)?.also { loaded += it }
                val decoder = if (loadWaveformDecoder) load(LamiQwenBundleContract.DECODER) else null
                val gpuWaveform = gpuBundle?.takeUnless { skipDiagnosticGpuWaveform || manageWaveformResidency }
                    ?.openWaveform()?.also { loaded += it }
                val waveformFactory = if (manageWaveformResidency) checkNotNull(gpuBundle)::openWaveform else null
                checkActive()
                val statefulBundle = gpuBundle?.takeIf { allowStatefulWaveform }
                val tailStudent = realtimeAssets?.let {
                    LamiQwenTailStudent.openIfRequested(checkNotNull(it.talkers.first().parentFile), checkActive)
                        ?.also { stage -> loaded += stage }
                }
                val runtime = measurePreparation("runtime_tensors") {
                    LamiQwenAuditionRuntime(bundle, main, predictor, decoder, gpuWaveform, waveformFactory, statefulBundle,
                        gpuBundle.takeIf { BuildConfig.DEBUG && bf16 != null },
                        loadWaveformDecoder || gpuBundle != null || realtimeAssets != null, talkerCandidate, candidate, optimizePredictor,
                        delta != null, batched != null || int8 != null, int8 != null, bf16 != null, useBf16DiagnosticHeads, realtimeAssets, tailStudent)
                }
                checkActive()
                if (realtimeAssets != null) Log.i(TAG,
                    "qwen_realtime_runtime talker=native_adaptive64_128_256 " +
                        "predictor=${runtime.realtimePredictorBackend} codebooks=16 waveform_threads=configured")
                if (gpuTalker != null) {
                    val predictorEvidence = when {
                        bf16 != null -> "ExecuTorch Code Predictor CPU, BF16 weights, FP32 arithmetic, KV delta"
                        int8 != null -> "ExecuTorch Code Predictor CPU, diagnostic INT8, full KV, 2-step prefill"
                        openDiagnosticPredictor != null -> "Code Predictor diagnostic override"
                        batched != null -> "ExecuTorch Code Predictor CPU, KV delta, 2-step prefill"
                        delta != null -> "ExecuTorch Code Predictor CPU, 16-slot grouped attention, KV delta"
                        else -> "ExecuTorch Code Predictor CPU"
                    }
                    Log.i(TAG, listOfNotNull(gpuTalker.hardwareEvidence, predictorEvidence, gpuWaveform?.hardwareEvidence)
                        .joinToString("; "))
                }
                return runtime
            } catch (error: Throwable) {
                loaded.asReversed().forEach { runCatching { it.close() } }
                throw error
            }
        }

        private suspend fun openBf16Predictor(
            bundle: LamiQwenGpuBundle, manifest: JSONObject, checkActive: suspend () -> Unit,
        ): LamiQwenBf16Stage? = try {
            measurePreparation("bf16_sha") { bundle.verifiedBf16Predictor(checkActive) }?.let {
                checkActive()
                measurePreparation("bf16_open") { LamiQwenBf16Stage.open(it, manifest) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "BF16 Code Predictor unavailable; trying FP32", failure)
            null
        } catch (failure: LinkageError) {
            Log.w(TAG, "BF16 Code Predictor runtime unavailable; trying FP32", failure)
            null
        }

        private inline fun <T> measurePreparation(stage: String, action: () -> T): T {
            if (!Log.isLoggable(TAG, Log.DEBUG)) return action()
            val started = SystemClock.elapsedRealtime()
            try {
                return action()
            } finally {
                Log.d(TAG, "qwen_preparation stage=$stage started_ms=$started elapsed_ms=${SystemClock.elapsedRealtime() - started}")
            }
        }

        private suspend fun loadDeltaPredictor(
            bundle: LamiQwenGpuBundle, batched: Boolean, threads: Int?, checkActive: suspend () -> Unit,
        ): Module? =
            try {
                bundle.verifiedCpuPredictor(batched, checkActive)?.let {
                    checkActive()
                    loadProgram(it, threads)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Optimized Code Predictor unavailable (batched=$batched)", failure)
                null
            }

        private fun loadProgram(bundle: LamiQwenBundleContract, name: String): Module =
            loadProgram(bundle.root.resolve(name))

        private fun loadProgram(file: File, threads: Int? = null): Module {
            val module = if (threads == null) Module.load(file.path, Module.LOAD_MODE_MMAP)
                else Module.load(file.path, Module.LOAD_MODE_MMAP, threads)
            try {
                module.loadMethod("forward")
                return module
            } catch (error: Throwable) {
                runCatching { module.close() }
                throw error
            }
        }
    }

    private class Matrix(
        file: File,
        private val rows: Int,
        private val packed: Boolean = false,
        packedBf16: Boolean = false,
    ) {
        init {
            require(!packedBf16 || packed)
        }

        private fun map(file: File): FloatBuffer = RandomAccessFile(file, "r").use {
            require(it.length() == rows.toLong() * WIDTH * Float.SIZE_BYTES) { "Invalid Qwen tensor: ${file.name}" }
            it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length())
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        }

        private val data = if (packedBf16) null else map(file).let { mapped ->
            if (packed) Tensor.allocateFloatBuffer(rows * WIDTH).also { destination ->
                LamiVoiceMatrixKernels.pack4(mapped, destination, rows)
            } else mapped
        }
        private val bf16Data = if (packedBf16) map(file).let { mapped ->
            lazy {
                ByteBuffer.allocateDirect(rows * WIDTH * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                    .asShortBuffer().also { destination -> LamiVoiceMatrixKernels.packBf16(mapped, destination, rows) }
            }
        } else null

        fun row(index: Int): FloatArray {
            check(!packed)
            require(index in 0 until rows)
            val data = checkNotNull(data)
            return FloatArray(WIDTH) { data.get(index * WIDTH + it) }
        }

        fun logits(hidden: FloatArray, parallelHeadStage: ((FloatBuffer, FloatArray) -> FloatArray?)? = null): FloatArray {
            val scores = when {
                bf16Data != null -> LamiVoiceMatrixKernels.logitsPackedBf16(bf16Data.value, hidden, rows)
                packed -> checkNotNull(data).let { weights ->
                    parallelHeadStage?.invoke(weights, hidden)
                        ?: LamiVoiceMatrixKernels.logitsPacked4(weights, hidden, rows)
                }
                else -> LamiVoiceMatrixKernels.logits(checkNotNull(data), hidden, rows)
            }
            check(scores.size == rows && scores.all(Float::isFinite)) { "Invalid Qwen codec logits" }
            return scores
        }
    }

    private class Decoder(
        private val module: Module,
        layers: Int,
        private val capacity: Int,
        private val axes: Int,
        private val manifest: JSONObject,
        deltaOutputs: Boolean = false,
        batchStart: Boolean = false,
    ) : LamiQwenCodeStage {
        private data class PositionInputs(
            val cosine: EValue,
            val sine: EValue,
            val mask: EValue,
            val position: EValue,
        )

        private class InitialBatch(val position: PositionInputs, deltaElements: Int?) {
            val hiddenBuffer = Tensor.allocateFloatBuffer(2 * WIDTH)
            val hiddenInput = EValue.from(Tensor.fromBlob(hiddenBuffer, longArrayOf(1, 2, WIDTH.toLong())))
            val delta = deltaElements?.let { Tensor.allocateFloatBuffer(2 * it) }
        }

        private val shape = longArrayOf(layers.toLong(), 1, 8, capacity.toLong(), 128)
        private val kBuffer = Tensor.allocateFloatBuffer(layers * 8 * capacity * 128)
        private val vBuffer = Tensor.allocateFloatBuffer(layers * 8 * capacity * 128)
        private val k = EValue.from(Tensor.fromBlob(kBuffer, shape))
        private val v = EValue.from(Tensor.fromBlob(vBuffer, shape))
        private val delta = if (deltaOutputs) Tensor.allocateFloatBuffer(layers * 8 * 128) else null
        private val zeroBlock = FloatArray(8 * capacity * 128)
        private val positionInputs = arrayOfNulls<PositionInputs>(capacity)
        private val hiddenBuffer = Tensor.allocateFloatBuffer(WIDTH)
        private val hiddenInput = EValue.from(Tensor.fromBlob(hiddenBuffer, longArrayOf(1, 1, WIDTH.toLong())))
        private val initialBatch = if (batchStart) {
            require(axes == 1 && capacity >= 2)
            InitialBatch(preparePositionInputs(position = 0, count = 2), delta?.capacity())
        } else null

        override fun reset() {
            for (buffer in listOf(kBuffer, vBuffer)) {
                buffer.clear()
                repeat(buffer.capacity() / zeroBlock.size) { buffer.put(zeroBlock) }
                buffer.rewind()
            }
        }

        private fun inputsAt(position: Int): PositionInputs = positionInputs[position] ?: preparePositionInputs(position, 1)
            .also { positionInputs[position] = it }

        private fun preparePositionInputs(position: Int, count: Int): PositionInputs {
            fun rotaryRows(key: String): FloatArray {
                val table = manifest.getJSONArray(key)
                val rows = List(count) { table.getJSONArray(position + it) }
                return FloatArray(axes * count * 128) { index -> rows[index / 128 % count].getDouble(index % 128).toFloat() }
            }
            val c = rotaryRows("rope_cos")
            val s = rotaryRows("rope_sin")
            val ropeShape = if (axes == 3) longArrayOf(3, 1, 1, 128) else longArrayOf(1, count.toLong(), 128)
            val mask = FloatArray(count * capacity) { if (it % capacity <= position + it / capacity) 0f else -1e9f }
            return PositionInputs(
                EValue.from(Tensor.fromBlob(c, ropeShape)),
                EValue.from(Tensor.fromBlob(s, ropeShape)),
                EValue.from(Tensor.fromBlob(mask, longArrayOf(1, 1, count.toLong(), capacity.toLong()))),
                EValue.from(Tensor.fromBlob(LongArray(count) { position.toLong() + it }, longArrayOf(count.toLong()))),
            )
        }

        override suspend fun startFrame(
            hidden: FloatArray, embedding: FloatArray, checkActive: suspend () -> Unit,
        ): FloatArray {
            val batch = initialBatch ?: return super<LamiQwenCodeStage>.startFrame(hidden, embedding, checkActive)
            checkActive()
            require(hidden.size == WIDTH && embedding.size == WIDTH)
            reset()
            batch.hiddenBuffer.clear()
            batch.hiddenBuffer.put(hidden).put(embedding).rewind()
            val inputs = batch.position
            val output = module.forward(batch.hiddenInput, k, v, inputs.cosine, inputs.sine, inputs.mask, inputs.position)
            checkActive()
            require(output.size == 3)
            val nextHidden = output[0].toTensor().dataAsFloatArray
            require(nextHidden.size == 2 * WIDTH && nextHidden.all(Float::isFinite))
            updateCache(output[1].toTensor(), kBuffer, 0, batch.delta, positions = 2)
            updateCache(output[2].toTensor(), vBuffer, 0, batch.delta, positions = 2)
            return nextHidden.copyOfRange(WIDTH, 2 * WIDTH)
        }

        override suspend fun step(hidden: FloatArray, position: Int, checkActive: suspend () -> Unit): FloatArray =
            forward(hidden, position, retainCache = true, checkActive)

        override suspend fun lastStep(hidden: FloatArray, position: Int, checkActive: suspend () -> Unit): FloatArray =
            forward(hidden, position, retainCache = false, checkActive)

        private suspend fun forward(
            hidden: FloatArray, position: Int, retainCache: Boolean, checkActive: suspend () -> Unit,
        ): FloatArray {
            checkActive()
            require(position in 0 until capacity && hidden.size == WIDTH)
            val inputs = inputsAt(position)
            hiddenBuffer.clear()
            hiddenBuffer.put(hidden)
            hiddenBuffer.rewind()
            val output = module.forward(hiddenInput, k, v, inputs.cosine, inputs.sine, inputs.mask, inputs.position)
            checkActive()
            require(output.size == 3)
            val nextHidden = output[0].toTensor().dataAsFloatArray
            require(nextHidden.size == WIDTH && nextHidden.all(Float::isFinite))
            if (retainCache) {
                updateCache(output[1].toTensor(), kBuffer, position)
                updateCache(output[2].toTensor(), vBuffer, position)
            }
            return nextHidden
        }

        override fun close() = module.close()

        private fun updateCache(
            source: Tensor, destination: FloatBuffer, position: Int, deltaBuffer: FloatBuffer? = delta, positions: Int = 1,
        ) {
            val output = deltaBuffer ?: destination
            require(source.numel() == output.capacity().toLong())
            output.clear()
            source.copyDataInto(output)
            output.rewind()
            if (deltaBuffer != null) LamiVoiceMatrixKernels.scatterKvDelta(deltaBuffer, destination, capacity, position, positions)
        }
    }
}
