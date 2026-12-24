package io.github.ninbyo02.lami.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.AudioTimestamp
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import io.github.ninbyo02.lami.util.DebugTraceFile
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val ANDROID_VOICE_MODEL_ID = "android-tts"

internal fun readVoiceAuditionModels(context: Context): List<VoiceAuditionModel> =
    qwenAuditionModels(context) + androidAuditionModels(context) +
        supertonicAuditionModels(context) + trainedKokoroAuditionModels(context) +
        kokoroAuditionModels(context)

internal fun resolveVoiceAuditionModel(context: Context, modelId: String): VoiceAuditionModel? {
    val models = readVoiceAuditionModels(context)
    val selected = models.firstOrNull { it.id == modelId }
    if (modelId in setOf(LamiSupertonicNpuBundle.MODEL_ID, LamiSupertonicGpuBundle.MODEL_ID) &&
        (selected == null || selected.unavailableReason != null)) {
        return models.firstOrNull { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
    }
    return selected
}

internal data class VoiceAuditionModel(
    val id: String,
    val label: String,
    val detail: String,
    val unavailableReason: String?,
    val open: () -> LamiResidentPcmSession,
    val splitText: (String) -> List<String> = { listOf(it) },
)

internal data class VoiceAuditionOption(
    val id: String,
    val label: String,
    val detail: String,
    val unavailableReason: String?,
)

internal data class VoiceAuditionResult(
    val firstAudioMs: Long,
    val tapToAudioMs: Long,
    val readyAtTap: Boolean,
    val preparationMs: Long,
    val synthesisMs: Long?,
    val totalMs: Long,
    val audioChunks: Int,
)

internal data class VoiceAuditionState(
    val options: List<VoiceAuditionOption> = emptyList(),
    val refreshing: Boolean = false,
    val busy: Boolean = false,
    val stopping: Boolean = false,
    val activeOptionId: String? = null,
    val preparingOptionId: String? = null,
    val readyOptionId: String? = null,
    val preparationMs: Long? = null,
    val error: String? = null,
    val results: Map<String, VoiceAuditionResult> = emptyMap(),
    val comparisonText: String? = null,
)

@MainThread
internal class VoiceAuditionController(
    scope: CoroutineScope,
    private val loadModels: suspend () -> List<VoiceAuditionModel>,
    private val playPcm: suspend (ReceiveChannel<FloatArray>, CompletableDeferred<Long>) -> Unit = ::playVoicePcm,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val synthesisDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val playbackDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(context: Context, scope: CoroutineScope) : this(
        scope, loadModels = { withContext(Dispatchers.IO) { readVoiceAuditionModels(context.applicationContext) } },
        playPcm = { chunks, started ->
            playVoicePcm(chunks, started, prepareTrackBeforePcm = false, mediaContext = context.applicationContext)
        },
    )

    private data class Resident(val generation: Long, val session: LamiResidentPcmSession, val preparationMs: Long)

    private val work = CoroutineScope(scope.coroutineContext.minusKey(Job) + SupervisorJob())
    private val sessionLock = Mutex()
    private val mutableState = MutableStateFlow(VoiceAuditionState())
    val state = mutableState.asStateFlow()
    private var models = emptyList<VoiceAuditionModel>()
    private var refreshJob: Job? = null
    private var preparation: Job? = null
    private var playback: Job? = null
    private var resident: Resident? = null
    private var playingSession: LamiResidentPcmSession? = null
    private var generation = 0L
    private var selectedModelId: String? = null
    private var foreground = false
    private var visible = false
    private var closed = false
    private var modelImportActive = false

    fun setForeground(active: Boolean) {
        if (closed || foreground == active) return
        foreground = active
        if (active) refresh() else {
            refreshJob?.cancel()
            mutableState.update { it.copy(refreshing = false) }
            invalidateSession()
        }
    }

    fun setVisible(active: Boolean) {
        if (closed || visible == active) return
        visible = active
        if (active) prepareSelection() else invalidateSession()
    }

    fun selectModel(optionId: String?) {
        if (closed || selectedModelId == optionId) return
        selectedModelId = optionId
        invalidateSession()
        prepareSelection()
    }

    fun refresh() {
        if (closed || modelImportActive || !foreground || state.value.busy) return
        refreshJob?.cancel()
        invalidateSession()
        mutableState.update { it.copy(refreshing = true) }
        refreshJob = work.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                models = loadModels()
                currentCoroutineContext().ensureActive()
                mutableState.update { current ->
                    current.copy(
                        options = models.map { VoiceAuditionOption(it.id, it.label, it.detail, it.unavailableReason) },
                        refreshing = false,
                        error = null,
                    )
                }
                prepareSelection()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                mutableState.update { it.copy(refreshing = false, error = "音声モデルの一覧を取得できませんでした") }
            }
        }
    }

    fun play(optionId: String, text: String) {
        if (closed || modelImportActive || !foreground || !visible || state.value.refreshing || state.value.busy || text.isBlank()) return
        val model = availableModel(optionId) ?: return
        val tapped = clock()
        val readyAtTap = state.value.readyOptionId == optionId
        selectModel(optionId)
        val owner = generation
        val phrase = text.trim()
        mutableState.update {
            it.copy(
                busy = true,
                activeOptionId = optionId,
                error = null,
                results = if (it.comparisonText == phrase) it.results - optionId else emptyMap(),
                comparisonText = phrase,
            )
        }
        playback = work.launch(start = CoroutineStart.UNDISPATCHED) {
            val priority = SpeechQualityRuntime.prioritize()
            var result: VoiceAuditionResult? = null
            var error: String? = null
            try {
                sessionLock.withLock {
                    try {
                        val active = prepareSession(model, owner)
                        playingSession = active.session
                        val started = clock()
                        result = measureVoiceAudition(active.session, model.splitText(phrase), started, tapped, readyAtTap,
                            active.preparationMs, playPcm, clock, synthesisDispatcher, playbackDispatcher)
                    } finally {
                        playingSession = null
                        // A stopped session can permanently close its IPC token.
                        if (result == null && resident?.generation == owner) releaseResident()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message?.takeIf(String::isNotBlank)?.take(180) ?: "音声を試聴できませんでした"
            } catch (_: LinkageError) {
                error = "この端末で音声モデルの実行ライブラリを読み込めませんでした"
            } finally {
                priority?.close()
                if (owner == generation) {
                    mutableState.update { current ->
                        current.copy(
                            busy = false,
                            stopping = false,
                            activeOptionId = null,
                            error = error,
                            results = result?.let { current.results + (optionId to it) } ?: current.results,
                        )
                    }
                }
            }
        }
    }

    private fun availableModel(optionId: String?): VoiceAuditionModel? =
        models.firstOrNull { it.id == optionId && it.unavailableReason == null }

    private fun prepareSelection() {
        if (closed || modelImportActive || !foreground || !visible || preparation?.isActive == true || state.value.refreshing || state.value.busy) return
        val model = availableModel(selectedModelId) ?: return
        if (state.value.readyOptionId == model.id) return
        val owner = generation
        preparation = work.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                sessionLock.withLock { prepareSession(model, owner) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                reportPreparationFailure(owner, failure.message?.takeIf(String::isNotBlank)?.take(180))
            } catch (_: LinkageError) {
                reportPreparationFailure(owner, "この端末で音声モデルの実行ライブラリを読み込めませんでした")
            }
        }
    }

    private suspend fun prepareSession(model: VoiceAuditionModel, owner: Long): Resident {
        currentCoroutineContext().ensureActive()
        check(owner == generation)
        resident?.let { if (it.generation == owner) return it }
        releaseResident()
        currentCoroutineContext().ensureActive()
        mutableState.update { it.copy(preparingOptionId = model.id, error = null) }
        val started = clock()
        var session: LamiResidentPcmSession? = null
        try {
            val opened = model.open().also { session = it }
            opened.prewarm()
            currentCoroutineContext().ensureActive()
            val prepared = Resident(owner, opened, clock() - started)
            resident = prepared
            mutableState.update {
                it.copy(preparingOptionId = null, readyOptionId = model.id, preparationMs = prepared.preparationMs)
            }
            return prepared
        } finally {
            session?.let { if (resident?.session !== it) closeSession(it) }
            if (owner == generation) mutableState.update { it.copy(preparingOptionId = null) }
        }
    }

    private fun reportPreparationFailure(owner: Long, message: String?) {
        if (owner != generation || state.value.busy) return
        mutableState.update { it.copy(preparingOptionId = null, error = message ?: "音声モデルを準備できませんでした") }
    }

    fun stop() {
        if (!state.value.busy || state.value.stopping) return
        mutableState.update { it.copy(stopping = true) }
        playingSession?.cancel()
        playback?.cancel()
    }

    /** Keep model discovery and native sessions stopped for the complete import transaction. */
    suspend fun <T> withModelImport(block: suspend () -> T): T {
        check(!closed) { "音声設定は既に閉じられています" }
        check(!modelImportActive) { "モデルの取り込みが進行中です" }
        modelImportActive = true
        val pending = listOfNotNull(refreshJob, preparation, playback)
        refreshJob?.cancel()
        mutableState.update { it.copy(refreshing = false) }
        invalidateSession()
        try {
            // Native prewarm/close can finish after cancellation. Do not let a cancelled
            // import re-enable discovery until every previous owner has released its files.
            withContext(NonCancellable) {
                pending.forEach { it.join() }
                sessionLock.withLock { releaseResident() }
            }
            currentCoroutineContext().ensureActive()
            check(!closed) { "音声設定は既に閉じられています" }
            return block()
        } finally {
            modelImportActive = false
            refresh()
        }
    }

    private fun invalidateSession() {
        generation++
        preparation?.cancel()
        preparation = null
        playingSession?.cancel()
        playback?.cancel()
        mutableState.update {
            it.copy(busy = false, stopping = false, activeOptionId = null, preparingOptionId = null,
                readyOptionId = null, preparationMs = null, error = null)
        }
        work.launch {
            sessionLock.withLock {
                if (resident?.generation != generation) releaseResident()
            }
        }
    }

    private suspend fun releaseResident() {
        val previous = resident ?: return
        resident = null
        if (previous.generation == generation) mutableState.update { it.copy(readyOptionId = null, preparationMs = null) }
        closeSession(previous.session)
    }

    private suspend fun closeSession(session: LamiResidentPcmSession) = withContext(NonCancellable) {
        try {
            session.close()
        } catch (_: Exception) {
            // The previous model no longer owns the selection or its UI state.
        } catch (_: LinkageError) {
            // A broken runtime must not prevent the next model from opening.
        }
    }

    fun close() {
        if (closed) return
        closed = true
        refreshJob?.cancel()
        invalidateSession()
        work.launch(start = CoroutineStart.UNDISPATCHED) {
            sessionLock.withLock { releaseResident() }
            work.cancel()
        }
    }
}

private suspend fun measureVoiceAudition(
    session: LamiResidentPcmSession,
    phrases: List<String>,
    started: Long,
    tapped: Long,
    readyAtTap: Boolean,
    preparationMs: Long,
    playPcm: suspend (ReceiveChannel<FloatArray>, CompletableDeferred<Long>) -> Unit,
    clock: () -> Long,
    synthesisDispatcher: CoroutineDispatcher,
    playbackDispatcher: CoroutineDispatcher,
): VoiceAuditionResult = coroutineScope {
    val chunks = Channel<FloatArray>(capacity = 2)
    val audioStarted = CompletableDeferred<Long>()
    var synthesisMs: Long? = null
    var count = 0
    launch(synthesisDispatcher) {
        try {
            for (phrase in phrases) {
                currentCoroutineContext().ensureActive()
                session.stream(phrase) { samples ->
                    currentCoroutineContext().ensureActive()
                    if (samples.isNotEmpty()) {
                        require(samples.all { it.isFinite() && it in -1f..1f }) { "生成した音声データが不正です" }
                        chunks.send(samples)
                        if (++count == 1) audioStarted.await()
                    }
                }
            }
            check(count > 0) { "音声モデルが音声を生成しませんでした" }
            synthesisMs = clock() - started
        } finally {
            chunks.close()
        }
    }
    withContext(playbackDispatcher) { playPcm(chunks, audioStarted) }
    val firstAudio = audioStarted.await()
    VoiceAuditionResult(
        firstAudioMs = firstAudio - started,
        tapToAudioMs = firstAudio - tapped,
        readyAtTap = readyAtTap,
        preparationMs = preparationMs,
        synthesisMs = synthesisMs,
        totalMs = clock() - started,
        audioChunks = count,
    )
}

internal suspend fun playVoicePcm(chunks: ReceiveChannel<FloatArray>, audioStarted: CompletableDeferred<Long>) =
    playVoicePcm(chunks, audioStarted, output = null)

internal suspend fun playVoicePcm(
    chunks: ReceiveChannel<FloatArray>,
    audioStarted: CompletableDeferred<Long>,
    output: AudioDeviceInfo?,
) = playVoicePcm(chunks, audioStarted, output, prepareTrackBeforePcm = false)

internal suspend fun playVoicePcm(
    chunks: ReceiveChannel<FloatArray>,
    audioStarted: CompletableDeferred<Long>,
    output: AudioDeviceInfo? = null,
    prepareTrackBeforePcm: Boolean,
    mediaContext: Context? = null,
) = playVoicePcm(
    chunks, audioStarted, output, onTrackReady = {}, onTrackDrained = {},
    prepareTrackBeforePcm = prepareTrackBeforePcm, onTrackProgress = null, mediaContext = mediaContext,
)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal suspend fun playVoicePcm(
    chunks: ReceiveChannel<FloatArray>,
    audioStarted: CompletableDeferred<Long>,
    output: AudioDeviceInfo?,
    onTrackReady: (AudioTrack) -> Unit,
    onTrackDrained: (AudioTrack) -> Unit,
    prepareTrackBeforePcm: Boolean = false,
    communicationUsage: Boolean = false,
    beforePlay: suspend (AudioTrack) -> Unit = {},
) = playVoicePcm(chunks, audioStarted, output, onTrackReady, onTrackDrained,
    prepareTrackBeforePcm, communicationUsage, onTrackProgress = null, beforePlay = beforePlay)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal suspend fun playVoicePcm(
    chunks: ReceiveChannel<FloatArray>,
    audioStarted: CompletableDeferred<Long>,
    output: AudioDeviceInfo?,
    onTrackReady: (AudioTrack) -> Unit,
    onTrackDrained: (AudioTrack) -> Unit,
    prepareTrackBeforePcm: Boolean = false,
    communicationUsage: Boolean = false,
    onTrackProgress: ((AudioTrack) -> Unit)?,
    mediaContext: Context? = null,
    beforePlay: suspend (AudioTrack) -> Unit = {},
) {
    val playbackContext = currentCoroutineContext()
    val trace = playbackContext[LiveConversationTtsTrace]
    val authorization = playbackContext[SpeechOutputAuthorization]
    if (authorization != null) {
        authorization.ensureCurrent()
        WakeWordStandby.pauseForPlayback().use {
            val mouth = playbackContext[LiveVoicePlayback]
            try {
                val stats = LamiPcmStreamPlayer.play(authorization.output.context, chunks, onStarted = {
                    val startedAt = SystemClock.elapsedRealtime()
                    audioStarted.complete(startedAt)
                    trace?.audioTrackStarted(startedAt)
                    mouth?.present(LiveVoiceMouth.SMALL)
                }, onProgress = {}, authorization = authorization)
                trace?.audioTrackDrained(stats.underruns)
            } finally {
                mouth?.present(LiveVoiceMouth.CLOSED)
            }
        }
        return
    }
    val presentation = playbackContext[ChatReplyAudioPresentation]
    val liveMouth = playbackContext[LiveVoicePlayback]
    val mediaDevice = when {
        communicationUsage -> null
        output?.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> output
        output != null -> null
        else -> mediaContext?.getSystemService(AudioManager::class.java)?.let { bluetoothSpeechMediaOutput(it) }
    }
    val queuedFirst = if (prepareTrackBeforePcm || mediaDevice != null) {
        playbackContext.ensureActive()
        null
    } else {
        chunks.receiveCatching().getOrNull() ?: return
    }
    val rate = LamiPcmContract.SAMPLE_RATE
    val minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
    check(minimum > 0) { "端末の音声出力を初期化できませんでした" }
    val usage = voicePcmUsage(output?.type, communicationUsage)
    val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
        .setBufferSizeInBytes(if (presentation == null) minimum else maxOf(minimum, rate * Float.SIZE_BYTES / 2))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
    var playing = false
    var wakePlayback: Closeable? = null
    var drained = false
    var presented = false
    var silentFrames = 0
    val mediaStartedAt = if (mediaDevice != null) SystemClock.elapsedRealtime() else null
    val outputOnset = if (trace?.observesPlayback == true) LivePcmOutputOnset() else null
    val mouthTimeline = liveMouth?.let {
        LivePcmMouthTimeline(rate, playbackContext[LivePcmSentencePauses], it.vowelEstimator(rate))
    }
    val onWritten = mouthTimeline?.let { it::queue }
    val monitorUnderruns = trace != null && Log.isLoggable("LamiPcmPlayback", Log.INFO)
    var reportedUnderruns = 0
    var presentationFrame = presentation?.playedFrames?.takeIf { it >= 0 }
    fun locatePresentation(samples: FloatArray, offset: Long) {
        outputOnset?.queued(samples, offset)
        if (presentation == null || presentationFrame != null) return
        val audible = samples.indexOfFirst { kotlin.math.abs(it) >= 0.01f }
        if (audible >= 0) presentationFrame = offset + audible + rate / 25
    }
    val timestamp = if (presentation != null || outputOnset != null || mouthTimeline != null) AudioTimestamp() else null
    fun speechHead() = (track.playbackHeadPosition.toUInt().toLong() - silentFrames).coerceAtLeast(0L)
    fun reportProgress() {
        if (monitorUnderruns) {
            val count = track.underrunCount
            if (count > reportedUnderruns) {
                reportedUnderruns = count
                Log.i("LamiPcmPlayback", "AudioTrack underrun; count=$count played_frames=${track.playbackHeadPosition.toUInt()} elapsed_ms=${SystemClock.elapsedRealtime()}")
            }
        }
        if (mouthTimeline == null && outputOnset == null && (presentation == null || presented)) return
        val frame = speechHead()
        val timestampFrame = timestamp?.takeIf { track.getTimestamp(it) }
            ?.let { (it.framePosition - silentFrames).coerceAtLeast(0L) }
        if (outputOnset?.presented(frame, timestampFrame) == true) trace?.audioPresented(SystemClock.elapsedRealtime())
        mouthTimeline?.let {
            val mouth = it.presented(minOf(frame, timestampFrame ?: frame), SystemClock.elapsedRealtime())
            liveMouth.present(mouth, isSentencePause = it.isSentencePause, replyExpression = it.replyExpression, vowel = it.vowel)
        }
        if (presentation == null || presented) return
        val target = presentationFrame ?: return
        if (frame < target) return
        if (timestampFrame != null && timestampFrame < target) return
        presented = true
        presentation.onPresented()
    }
    val onProgress: (() -> Unit)? = if (timestamp != null || onTrackProgress != null || mediaDevice != null) {
        {
            check(mediaDevice == null || track.isOnBluetoothMediaOutput(mediaDevice)) {
                "Bluetoothのメディア出力が切断されました"
            }
            reportProgress()
            onTrackProgress?.invoke(track)
        }
    } else null
    val writeBlockSize = if (presentation == null) 1024 else rate / 100
    suspend fun prepareSpeechStart(initial: FloatArray): FloatArray {
        val startupBuffer = playbackContext[LamiPcmStartupBuffer]
        val first = if (startupBuffer == null) initial else {
            trace?.mark("audio_startup_buffer_start")
            LamiPcmPrebuffer.collect(chunks,
                LamiPcmPrebufferConfig(minimumMs = startupBuffer.minimumMs,
                    maximumMs = startupBuffer.minimumMs, gapSafetyMarginMs = 0),
                nowMs = SystemClock::elapsedRealtime, onChunk = {}, firstChunk = initial)
                .also { trace?.mark("audio_startup_buffer_end") }
        }
        if ((presentation?.startupReserveMillis ?: 0L) > 0L) {
            trace?.mark("audio_startup_reserve_start")
            presentation?.awaitStartupReserve()
            trace?.mark("audio_startup_reserve_end")
        }
        return first
    }
    try {
        check(track.state == AudioTrack.STATE_INITIALIZED) { "端末の音声出力を初期化できませんでした" }
        check(mediaDevice != null || output == null || track.setPreferredDevice(output)) { "選択した音声出力を使用できませんでした" }
        playbackContext.ensureActive()
        onTrackReady(track)
        val first = if (mediaDevice != null) {
            coroutineScope {
                val pendingPcm = async {
                    chunks.receiveCatching().let { result ->
                        result.exceptionOrNull()?.let { throw it }
                        result.getOrNull()?.let { prepareSpeechStart(it) }
                    }
                }
                wakePlayback = WakeWordStandby.acquireMediaPlayback()
                beforePlay(track)
                trace?.mark("bluetooth_media_route_start")
                silentFrames = prepareBluetoothMediaPcm(track, mediaDevice,
                    firstPcmReady = { pendingPcm.isCompleted },
                    onPlaying = { playing = true })
                trace?.mark("bluetooth_media_route_ready")
                pendingPcm.await()
            }
        } else (queuedFirst ?: chunks.receiveCatching().getOrNull())?.let { prepareSpeechStart(it) }
        if (first == null) return
        locatePresentation(first, 0L)
        if (mediaDevice == null) beforePlay(track)
        playbackContext.ensureActive()
        if (mediaDevice != null) onProgress?.invoke()
        val primed = track.write(first, 0, minOf(first.size, track.bufferSizeInFrames), AudioTrack.WRITE_BLOCKING)
        check(primed > 0) { "端末の音声出力を開始できませんでした" }
        onWritten?.invoke(first, 0, primed)
        val startThreshold = if (mediaDevice == null) {
            track.setStartThresholdInFrames(primed).also {
                playbackContext.ensureActive()
                wakePlayback = WakeWordStandby.pauseForPlayback()
                track.play()
                playing = true
            }
        } else 1
        val startedAt = SystemClock.elapsedRealtime()
        audioStarted.complete(startedAt)
        trace?.audioTrackStarted(startedAt)
        if (mediaStartedAt != null && mediaContext != null) {
            DebugTraceFile.append(mediaContext, "${System.currentTimeMillis()} [LamiPcmPlayback] " +
                "bluetooth_media_speech_started wait_ms=${startedAt - mediaStartedAt} " +
                "silent_frames=$silentFrames output_type=${mediaDevice?.type}")
        }
        Log.i("LamiPcmPlayback", "AudioTrack started; output_type=${track.routedDevice?.type ?: output?.type} elapsed_ms=$startedAt usage=$usage")
        var frames = primed + writeAuditionSamples(track, first, primed, onProgress, writeBlockSize, onWritten)
        while (true) {
            val received = if (onProgress == null) chunks.receiveCatching() else select<ChannelResult<FloatArray>?> {
                chunks.onReceiveCatching { it }
                onTimeout(10L) { null }
            }
            if (received == null) {
                onProgress?.invoke()
                continue
            }
            val chunk = received.getOrNull()
            if (chunk == null) {
                received.exceptionOrNull()?.let { throw it }
                break
            }
            locatePresentation(chunk, frames.toLong())
            frames += writeAuditionSamples(track, chunk, 0, onProgress, writeBlockSize, onWritten)
        }
        presentationFrame = presentationFrame?.coerceAtMost(frames.toLong())
        // Keep the media route until the last speech frames have left the Bluetooth transport.
        val tail = if (mediaDevice == null) rate / 20 else rate * 150 / 1_000
        writeAuditionSamples(track, FloatArray(tail), 0, onProgress, writeBlockSize, onWritten)
        val endFrames = if (mediaDevice == null) frames else frames + tail
        // After an underrun, the remaining PCM may be shorter than the restart threshold.
        if (startThreshold > 1 && speechHead() < frames) {
            playbackContext.ensureActive()
            track.setStartThresholdInFrames(1)
        }
        val deadline = SystemClock.elapsedRealtime() + 2_000 + track.bufferSizeInFrames * 1_000L / rate
        while (speechHead() < endFrames) {
            check(SystemClock.elapsedRealtime() < deadline) { "音声の再生完了を確認できませんでした" }
            onProgress?.invoke()
            delay(if (presentation == null) 15 else 3)
        }
        onProgress?.invoke()
        drained = true
        val underruns = track.underrunCount
        playbackContext[SpeechQualityCapture]?.playbackDrained(underruns)
        trace?.audioTrackDrained(underruns)
        Log.i("LamiPcmPlayback", "AudioTrack drained; underruns=$underruns")
        onTrackDrained(track)
    } finally {
        if (trace != null && playing && !drained) {
            runCatching { trace.audioTrackInterrupted(track.underrunCount) }
        }
        if (playing) runCatching {
            if (mediaDevice != null && !drained) track.setVolume(0f)
            track.pause()
            if (mediaDevice != null && !drained) track.flush()
        }
        try {
            track.release()
        } finally {
            wakePlayback?.close()
        }
        trace?.audioTrackReleased(if (drained) "drained" else if (playing) "interrupted" else "not_started")
    }
}

internal fun voicePcmUsage(outputType: Int?, communicationUsage: Boolean): Int =
    when {
        communicationUsage -> AudioAttributes.USAGE_VOICE_COMMUNICATION
        outputType == null || outputType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
            outputType == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || isWiredSpeechOutput(outputType) -> AudioAttributes.USAGE_MEDIA
        else -> AudioAttributes.USAGE_VOICE_COMMUNICATION
    }

private suspend fun writeAuditionSamples(
    track: AudioTrack, samples: FloatArray, start: Int, onProgress: (() -> Unit)?,
    blockSize: Int = if (onProgress == null) 1024 else LamiPcmContract.SAMPLE_RATE / 100,
    onWritten: ((FloatArray, Int, Int) -> Unit)? = null,
): Int {
    var offset = start
    while (offset < samples.size) {
        currentCoroutineContext().ensureActive()
        val written = track.write(samples, offset, minOf(blockSize, samples.size - offset), AudioTrack.WRITE_BLOCKING)
        check(written > 0) { "試聴音声を書き込めませんでした" }
        onWritten?.invoke(samples, offset, written)
        offset += written
        onProgress?.invoke()
    }
    return offset - start
}
