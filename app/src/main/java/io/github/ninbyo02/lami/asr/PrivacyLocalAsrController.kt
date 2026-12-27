package io.github.ninbyo02.lami.asr

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import io.github.ninbyo02.lami.asr.foundation.audio.AudioCaptureEvent
import io.github.ninbyo02.lami.asr.foundation.audio.AudioCaptureInput
import io.github.ninbyo02.lami.asr.foundation.audio.AudioCaptureObserver
import io.github.ninbyo02.lami.asr.foundation.audio.AudioFrameSource
import io.github.ninbyo02.lami.asr.foundation.audio.AudioRecordFrameSource
import io.github.ninbyo02.lami.asr.foundation.audio.ContinuousAudioFrameSource
import io.github.ninbyo02.lami.asr.foundation.audio.GainAudioCaptureInput
import io.github.ninbyo02.lami.asr.foundation.model.ModelInstallationException
import io.github.ninbyo02.lami.asr.foundation.session.AsrPhase
import io.github.ninbyo02.lami.asr.foundation.session.AsrSessionCoordinator
import io.github.ninbyo02.lami.asr.foundation.transcript.TranscriptRevision
import io.github.ninbyo02.lami.asr.foundation.vad.AsrListeningSettings
import io.github.ninbyo02.lami.asr.foundation.vad.VadEndpointPolicy
import io.github.ninbyo02.lami.asr.foundation.vad.VadEndpointTerminal
import io.github.ninbyo02.lami.asr.foundation.vad.DiscardReason
import io.github.ninbyo02.lami.asr.platform.audio.AndroidAudioRecordInput
import io.github.ninbyo02.lami.asr.platform.audio.AndroidMicrophonePermissionGate
import io.github.ninbyo02.lami.asr.platform.audio.AudioInputSource
import io.github.ninbyo02.lami.asr.platform.model.AndroidLocalModelStore
import io.github.ninbyo02.lami.asr.platform.sherpa.SherpaOfflineAsrEngine
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import java.io.Closeable
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class PrivacyAsrPhase {
    PREPARING,
    MODEL_REQUIRED,
    READY,
    LISTENING,
    FINAL,
    COMMITTED,
    MEETING_LISTENING,
    MEETING_REVIEW,
    MEETING_COMMITTED,
    ERROR,
}

internal data class PrivacyAsrScreenState(
    val phase: PrivacyAsrPhase = PrivacyAsrPhase.PREPARING,
    val detail: String = "モデルを検証しています。",
    val transcript: TranscriptRevision? = null,
    val endReason: io.github.ninbyo02.lami.asr.foundation.vad.FinalizeReason? = null,
)

internal interface PrivacyAsrSession {
    val stagingPath: String

    suspend fun prepare(): PrivacyAsrScreenState
    suspend fun importModel(uris: List<Uri>): PrivacyAsrScreenState
    suspend fun recordUtterance(): PrivacyAsrScreenState
    suspend fun recordMeetingUtterance(): PrivacyAsrScreenState = recordUtterance()
    suspend fun endMeetingCapture() = Unit
    fun setAudioCaptureObserver(observer: AudioCaptureObserver) = Unit
    suspend fun cancel(): PrivacyAsrScreenState
    fun releaseReview(): PrivacyAsrScreenState
    fun commit(editedText: String): PrivacyAsrScreenState
    fun discard(): PrivacyAsrScreenState

    /** Waits for active work and releases its resources. A failed close can be retried. */
    suspend fun close()
}

internal class PrivacyLocalAsrController(
    context: Context,
    private val conversationAudio: ConversationAudioRoute = ConversationAudioRoute.NONE,
    private val audioInputSource: AudioInputSource = AudioInputSource.MIC,
    private val audioInputGain: Double = 1.0,
    private val listeningSettings: AsrListeningSettings = AsrListeningSettings(),
    private val engine: io.github.ninbyo02.lami.asr.foundation.asr.AsrEngine = SherpaOfflineAsrEngine(),
    private val preparedModel: io.github.ninbyo02.lami.asr.foundation.asr.VerifiedModel? = null,
    private val captureInputFactory: (() -> AudioCaptureInput)? = null,
) : PrivacyAsrSession {
    private val appContext = context.applicationContext
    private val modelStore = AndroidLocalModelStore(appContext)
    private val coordinator = AsrSessionCoordinator(engine)
    @Volatile
    private var captureObserver = AudioCaptureObserver.NONE
    private val lifecycleMonitor = Any()
    private val closeMutex = Mutex()
    private val activeOperations = mutableSetOf<Job>()
    private val ownedCaptures = mutableMapOf<AutoCloseable, Closeable>()
    private val meetingCaptureOpenMutex = Mutex()
    private var lifecycle = Lifecycle.OPEN
    private var meetingCapture: ContinuousAudioFrameSource? = null
    private var singleCapture: AudioRecordFrameSource? = null
    private var lastEndpointTerminal: VadEndpointTerminal? = null
    private val finishRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    suspend fun stopAndKeep() = withContext(Dispatchers.IO) {
        val capture = synchronized(lifecycleMonitor) {
            if (lifecycle != Lifecycle.OPEN) return@withContext
            finishRequested.set(true)
            singleCapture
        }
        runCatching { capture?.finish() }
        Unit
    }

    override val stagingPath: String
        get() = modelStore.stagingPath

    override fun setAudioCaptureObserver(observer: AudioCaptureObserver) {
        captureObserver = observer
    }

    override suspend fun prepare(): PrivacyAsrScreenState = whileOpen {
        tracePrepare("begin")
        try {
            resetCoordinatorAfterFailure()
            tracePrepare("model_load_begin")
            val model = preparedModel ?: modelStore.loadOrInstall()
            tracePrepare("model_verified")
            currentCoroutineContext().ensureActive()
            coordinator.prepare(model)
            tracePrepare("engine_${coordinator.state.phase}_${coordinator.state.errorMessage.orEmpty()}")
            stateAfterPrepare()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            tracePrepare("failed_${failure.javaClass.simpleName}")
            val missing = runCatching { modelStore.missingStagedFiles() }.getOrDefault(emptyList())
            if (missing.isNotEmpty()) {
                PrivacyAsrScreenState(
                    phase = PrivacyAsrPhase.MODEL_REQUIRED,
                    detail = "固定モデルが不足しています: ${missing.joinToString()}",
                )
            } else {
                val safeDetail = if (failure is ModelInstallationException) {
                    failure.message
                } else {
                    "prepare failed: ${failure.javaClass.simpleName}"
                }
                errorState(safeDetail)
            }
        }
    }

    private fun tracePrepare(stage: String) {
        if (io.github.ninbyo02.lami.BuildConfig.DEBUG) android.util.Log.i("LamiAsr", "prepare stage=$stage")
    }

    override suspend fun importModel(uris: List<Uri>): PrivacyAsrScreenState =
        whileOpen {
            try {
                resetCoordinatorAfterFailure()
                val model = modelStore.importSelected(uris)
                currentCoroutineContext().ensureActive()
                coordinator.prepare(model)
                stateAfterPrepare("モデルを検証して端末内へ導入しました。")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                val safeDetail = if (failure is ModelInstallationException) {
                    failure.message
                } else {
                    "model import failed: ${failure.javaClass.simpleName}"
                }
                errorState(safeDetail)
            }
        }

    override suspend fun recordUtterance(): PrivacyAsrScreenState = recordSingleUtterance(wakeCandidate = false)

    suspend fun recordWakeWordUtterance(): PrivacyAsrScreenState = recordSingleUtterance(wakeCandidate = true)

    private suspend fun recordSingleUtterance(wakeCandidate: Boolean): PrivacyAsrScreenState = whileOpen {
        try {
            if (finishRequested.get()) return@whileOpen readyState("音声入力を停止しました。")
            val microphone = WakeWordStandby.acquireInteractiveMicrophone()
            val source = try {
                conversationAudio.start()
                synchronized(lifecycleMonitor) {
                    checkOpen()
                    check(singleCapture == null) { "single capture is already active" }
                    createCaptureSource(DEFAULT_CAPTURE_BUFFER_FRAMES).also {
                        singleCapture = it
                        ownedCaptures[it] = microphone
                    }
                }
            } catch (failure: Throwable) {
                microphone.close()
                throw failure
            }
            try {
                if (finishRequested.get()) source.finish()
                recognize(source, wakeCandidate)
            } finally {
                try {
                    closeCapture(source)
                } finally {
                    synchronized(lifecycleMonitor) { singleCapture = null }
                }
            }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            io.github.ninbyo02.lami.util.DebugTraceFile.append(appContext,
                "[LAMI_ASR] capture_cancelled type=${cancelled.javaClass.simpleName} endpoint=$lastEndpointTerminal")
            val noSpeech = (lastEndpointTerminal as? VadEndpointTerminal.Discard)?.reason == DiscardReason.NO_SPEECH
            readyState(if (noSpeech) "声を確認できませんでした。合図の後にもう一度話してください。" else "認識をキャンセルしました。")
        } catch (failure: Throwable) {
            errorState("record failed: ${failure.javaClass.simpleName}")
        } finally {
            safeNotifyCaptureEvent(AudioCaptureEvent.Inactive)
            conversationAudio.stop()
        }
    }

    override suspend fun recordMeetingUtterance(): PrivacyAsrScreenState =
        whileOpen {
            try {
                val (capture, segment) = openMeetingSegmentSource()
                val result = recognize(segment)
                val overflowed = capture.bufferOverflowed
                if (overflowed || result.phase == PrivacyAsrPhase.ERROR) {
                    closeFailedMeetingCapture(capture)
                }
                if (overflowed) result.copy(detail = MEETING_CAPTURE_OVERFLOW_DETAIL) else result
            } catch (_: CancellationException) {
                val context = currentCoroutineContext()
                if (!context.isActive) {
                    try {
                        closeMeetingCapture()
                    } finally {
                        conversationAudio.stop()
                    }
                    context.ensureActive()
                }
                readyState("認識をキャンセルしました。")
            } catch (failure: Throwable) {
                closeMeetingCapture()
                conversationAudio.stop()
                errorState("meeting record failed: ${failure.javaClass.simpleName}")
            }
        }

    override suspend fun endMeetingCapture() = whileOpen {
        try {
            closeMeetingCapture()
        } finally {
            conversationAudio.stop()
        }
    }

    override suspend fun cancel(): PrivacyAsrScreenState = whileOpen {
        val capture = detachMeetingCapture()
        val stopFailure = runCatching { capture?.stop() }.exceptionOrNull()
        val coordinatorFailure = runCatching {
            when (coordinator.state.phase) {
                AsrPhase.LISTENING, AsrPhase.FINALIZING -> coordinator.cancelAndDiscard()
                AsrPhase.REVIEWING -> coordinator.discardReview()
                AsrPhase.READY -> Unit
                else -> error("cancel requires an active or reviewable session")
            }
        }.exceptionOrNull()
        val closeFailure = runCatching {
            if (capture != null) closeDetachedMeetingCapture(capture)
        }.exceptionOrNull()
        conversationAudio.stop()
        val failure = stopFailure ?: coordinatorFailure ?: closeFailure
        if (failure == null) {
            readyState("認識をキャンセルしました。")
        } else {
            errorState("cancel failed: ${failure.javaClass.simpleName}")
        }
    }

    override fun releaseReview(): PrivacyAsrScreenState = synchronized(lifecycleMonitor) {
        checkOpen()
        coordinator.discardReview()
        readyState()
    }

    override fun commit(editedText: String): PrivacyAsrScreenState = synchronized(lifecycleMonitor) {
        checkOpen()
        val final = checkNotNull(coordinator.state.transcript)
        val normalized = editedText.trim()
        check(normalized.isNotEmpty()) { "committed transcript is blank" }
        val reviewed = if (normalized == final.text) final else final.revise(normalized)
        val committed = reviewed.commit()
        coordinator.discardReview()
        PrivacyAsrScreenState(
            phase = PrivacyAsrPhase.COMMITTED,
            detail = "文字起こしを確定しました。",
            transcript = committed,
        )
    }

    override fun discard(): PrivacyAsrScreenState = synchronized(lifecycleMonitor) {
        checkOpen()
        coordinator.discardReview()
        readyState("文字起こしを破棄しました。")
    }

    private suspend fun recognize(source: AudioFrameSource, wakeCandidate: Boolean = false): PrivacyAsrScreenState {
        lastEndpointTerminal = null
        coordinator.start(
            source = source,
            vad = listeningSettings.createVad(),
            endpointPolicy = VadEndpointPolicy(config = if (wakeCandidate) {
                listeningSettings.wakeEndpointConfig()
            } else {
                listeningSettings.endpointConfig()
            }, onTerminal = { terminal ->
                lastEndpointTerminal = terminal
                io.github.ninbyo02.lami.util.DebugTraceFile.append(appContext, "[LAMI_ASR] endpoint=$terminal")
            }),
        )
        while (coordinator.consumeNextFrame()) {
            // Frame consumption observes cancellation while the coordinator owns the resources.
        }
        currentCoroutineContext().ensureActive()
        val result = coordinator.state
        return if (result.phase == AsrPhase.REVIEWING) {
            PrivacyAsrScreenState(
                phase = PrivacyAsrPhase.FINAL,
                detail = "端末内認識が完了しました。",
                transcript = result.transcript,
                endReason = (lastEndpointTerminal as? VadEndpointTerminal.Finalize)?.reason,
            )
        } else {
            errorState(result.errorMessage)
        }
    }

    @SuppressLint("MissingPermission")
    private fun createCaptureSource(capacityFrames: Int): AudioRecordFrameSource {
        val permissionGate = AndroidMicrophonePermissionGate(appContext)
        check(permissionGate.isGranted()) { "microphone permission is not granted" }
        GainAudioCaptureInput.requireValidGain(audioInputGain)
        val platformInput = captureInputFactory?.invoke() ?: AndroidAudioRecordInput.create(source = audioInputSource)
        return AudioRecordFrameSource(
            input = if (audioInputGain == 1.0) {
                platformInput
            } else {
                GainAudioCaptureInput(platformInput, audioInputGain)
            },
            permissionGate = permissionGate,
            observer = AudioCaptureObserver { event ->
                if (event == AudioCaptureEvent.Started) {
                    val id = platformInput.routedDeviceId()
                    val device = appContext.getSystemService(android.media.AudioManager::class.java)
                        .getDevices(android.media.AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == id }
                    io.github.ninbyo02.lami.util.DebugTraceFile.append(appContext,
                        "[LAMI_ASR] capture_started route=$id type=${device?.type} source=$audioInputSource")
                }
                safeNotifyCaptureEvent(event)
            },
            capacityFrames = capacityFrames,
        )
    }

    private suspend fun openMeetingSegmentSource(): Pair<ContinuousAudioFrameSource, AudioFrameSource> =
        meetingCaptureOpenMutex.withLock {
            val existing = synchronized(lifecycleMonitor) {
                checkOpen()
                meetingCapture?.let { it to it.openSegment() }
            }
            if (existing != null) return@withLock existing
            val microphone = WakeWordStandby.acquireInteractiveMicrophone()
            val capture = try {
                conversationAudio.start()
                synchronized(lifecycleMonitor) {
                    checkOpen()
                    ContinuousAudioFrameSource(createCaptureSource(MEETING_CAPTURE_BUFFER_FRAMES)).also {
                        meetingCapture = it
                        ownedCaptures[it] = microphone
                    }
                }
            } catch (failure: Throwable) {
                microphone.close()
                throw failure
            }
            synchronized(lifecycleMonitor) {
                checkOpen()
                capture to capture.openSegment()
            }
        }

    private suspend fun closeFailedMeetingCapture(capture: ContinuousAudioFrameSource) {
        meetingCaptureOpenMutex.withLock {
            val detached = detachMeetingCapture(capture) ?: return@withLock
            try {
                closeDetachedMeetingCapture(detached)
            } finally {
                conversationAudio.stop()
            }
        }
    }

    private fun detachMeetingCapture(expected: ContinuousAudioFrameSource? = null): ContinuousAudioFrameSource? =
        synchronized(lifecycleMonitor) {
            if (expected != null && meetingCapture !== expected) return@synchronized null
            meetingCapture.also { meetingCapture = null }
        }

    private fun closeMeetingCapture() {
        val capture = detachMeetingCapture() ?: return
        closeDetachedMeetingCapture(capture)
    }

    private fun closeDetachedMeetingCapture(capture: ContinuousAudioFrameSource) {
        try {
            closeCapture(capture)
        } finally {
            safeNotifyCaptureEvent(AudioCaptureEvent.Inactive)
        }
    }

    private fun closeCapture(capture: AutoCloseable) {
        capture.close()
        synchronized(lifecycleMonitor) { ownedCaptures.remove(capture) }?.close()
    }

    private fun safeNotifyCaptureEvent(event: AudioCaptureEvent) {
        try {
            captureObserver.onEvent(event)
        } catch (_: RuntimeException) {
            // UI metering is observational and must never alter recognition.
        }
    }

    private suspend fun resetCoordinatorAfterFailure() {
        if (coordinator.state.phase == AsrPhase.ERROR) {
            coordinator.resetAfterFailure()
        }
    }

    private fun stateAfterPrepare(
        detail: String = "端末内モデルの準備が完了しました。",
    ): PrivacyAsrScreenState = when (coordinator.state.phase) {
        AsrPhase.READY -> readyState(detail)
        else -> errorState(coordinator.state.errorMessage)
    }

    private fun readyState(
        detail: String = "端末内モデルの準備が完了しました。",
    ) = PrivacyAsrScreenState(
        phase = PrivacyAsrPhase.READY,
        detail = detail,
    )

    private fun errorState(message: String?) = PrivacyAsrScreenState(
        phase = PrivacyAsrPhase.ERROR,
        detail = message ?: "ASR処理に失敗しました。",
    )

    private fun checkOpen() {
        check(lifecycle == Lifecycle.OPEN) { "ASR controller is closing or closed" }
    }

    private suspend fun <T> whileOpen(operation: suspend () -> T): T = withContext(Dispatchers.IO) {
        val job = coroutineContext.job
        synchronized(lifecycleMonitor) {
            checkOpen()
            activeOperations += job
        }
        try {
            operation()
        } finally {
            synchronized(lifecycleMonitor) { activeOperations -= job }
        }
    }

    override suspend fun close() = withContext(NonCancellable) {
        withContext(Dispatchers.IO) { closeMutex.withLock { closeResources() } }
    }

    private suspend fun closeResources() {
        val operations = synchronized(lifecycleMonitor) {
            if (lifecycle == Lifecycle.CLOSED) return
            lifecycle = Lifecycle.CLOSING
            activeOperations.toList()
        }
        // Cancelling the owners wakes suspended readers; native calls finish before releasing their engine.
        operations.forEach { it.cancel() }
        operations.joinAll()

        val captures = synchronized(lifecycleMonitor) {
            meetingCapture = null
            ownedCaptures.keys.toList()
        }
        var failureMessage: String? = null
        fun release(operation: String, action: () -> Unit) {
            try {
                action()
            } catch (failure: Throwable) {
                if (failureMessage == null) {
                    failureMessage = "$operation failed: ${failure.javaClass.simpleName}"
                }
            }
        }
        for (capture in captures) {
            release("capture.close") {
                if (capture is ContinuousAudioFrameSource) closeDetachedMeetingCapture(capture)
                else closeCapture(capture)
            }
        }
        release("audio route stop", conversationAudio::stop)
        release("coordinator.close", coordinator::close)
        failureMessage?.let { throw IllegalStateException(it) }
        synchronized(lifecycleMonitor) { lifecycle = Lifecycle.CLOSED }
    }

    private enum class Lifecycle {
        OPEN,
        CLOSING,
        CLOSED,
    }

    private companion object {
        const val DEFAULT_CAPTURE_BUFFER_FRAMES = 25
        // Retain up to 30 seconds of unread audio in memory (960,000 bytes of PCM16).
        const val MEETING_CAPTURE_BACKLOG_SECONDS = 30
        const val MEETING_CAPTURE_BUFFER_FRAMES = MEETING_CAPTURE_BACKLOG_SECONDS * 50
        const val MEETING_CAPTURE_OVERFLOW_DETAIL =
            "読み取り待ちの音声が${MEETING_CAPTURE_BACKLOG_SECONDS}秒分の上限を超えたため、" +
                "会議録音を停止しました。未処理の音声は破棄されました。"
    }
}
