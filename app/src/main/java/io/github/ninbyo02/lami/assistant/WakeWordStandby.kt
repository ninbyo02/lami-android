package io.github.ninbyo02.lami.assistant

import android.os.SystemClock
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordDetection
import io.github.ninbyo02.lami.asr.platform.sva.SvaArmResult
import io.github.ninbyo02.lami.asr.platform.sva.SvaDspSimulation
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val EXTRA_ASSISTANT_WAKE_INVOCATION = "io.github.ninbyo02.lami.assistant.WAKE_INVOCATION"

internal enum class WakeWordStandbyStatus(val label: String) {
    OFF("無効"),
    PAUSED("音声入力・再生やアシスタント処理の完了後に待機します"),
    PREPARING("呼びかけ待機を準備しています…"),
    LISTENING("呼びかけを待っています"),
    VERIFYING("呼びかけを確認しています…"),
    HEADSET_UNAVAILABLE("ヘッドセットのマイクを接続すると待機を再開します"),
    MICROPHONE_UNAVAILABLE("マイクが使用できるまで再試行します"),
    ERROR("呼びかけ待機を開始できませんでした"),
}

internal enum class WakeWordVerificationResult { NONE, PENDING, CONFIRMED, BIASED_CONFIRMED, REJECTED, INTERRUPTED }

internal enum class WakeWordBackend { INACTIVE, CPU, QUALCOMM_SVA, SIMULATED_DSP }

internal data class WakeWordBackendState(
    val backend: WakeWordBackend,
    val fallback: Boolean = false,
    val headset: Boolean = false,
)

internal data class SvaWakeDiagnostics(
    val armed: Long = 0,
    val captures: Long = 0,
    val confirmations: Long = 0,
    val fallbacks: Long = 0,
    val lastTriggerElapsedMs: Long = 0,
    val lastCaptureDelayMs: Int = 0,
    val lastCapturePreambleMs: Int = 0,
    val lastKeywordEndMs: Int = 0,
    val lastDspConfidence: Int = -1,
    val lastTriggerToFeedbackMs: Long? = null,
    val modelLoads: Long = 0,
    val modelReuses: Long = 0,
    val modelReuseFallbacks: Long = 0,
    val armMillisTotal: Long = 0,
    val lastArmMillis: Long = 0,
    val rejectedRearms: Long = 0,
    val rejectedRearmMillisTotal: Long = 0,
    val lastRejectedRearmMillis: Long? = null,
)

/** Process-local diagnostics contain only timing and decision counts, never speech or transcripts. */
internal data class WakeWordVerificationDiagnostics(
    val candidates: Long = 0,
    val confirmed: Long = 0,
    val rejected: Long = 0,
    val lastCandidateElapsedMs: Long = 0,
    val lastAudioMs: Int = 0,
    val lastWakeAudioMs: Int = 0,
    val lastFeedbackMs: Long? = null,
    val lastHapticRequested: Boolean = false,
    val lastVerificationMs: Long = 0,
    val lastResult: WakeWordVerificationResult = WakeWordVerificationResult.NONE,
    val retries: Long = 0,
    val lastRetryAudioMs: Int = 0,
)

/** Process-local standby status, microphone arbitration and a short-lived invocation ticket. */
internal object WakeWordStandby {
    val microphone = Mutex()
    private val communicationRoute = Mutex()
    private val standbyCommunicationRoute = Mutex()
    private val mutableStatus = MutableStateFlow(WakeWordStandbyStatus.OFF)
    val status = mutableStatus.asStateFlow()
    private val mutableBackend = MutableStateFlow(WakeWordBackendState(WakeWordBackend.INACTIVE))
    val backend = mutableBackend.asStateFlow()
    private val sva = MutableStateFlow(SvaWakeDiagnostics())
    val svaDiagnostics: SvaWakeDiagnostics get() = sva.value
    private val interactiveMicrophones = MutableStateFlow(0)
    val interactiveMicrophoneUsers = interactiveMicrophones.asStateFlow()
    private val playback = MutableStateFlow(0)
    val playbackUsers = playback.asStateFlow()
    private val diagnostics = MutableStateFlow(WakeWordVerificationDiagnostics())
    val verificationDiagnostics: WakeWordVerificationDiagnostics get() = diagnostics.value
    private val tickets = WakeWordInvocationTickets(SystemClock::elapsedRealtime)

    fun update(status: WakeWordStandbyStatus) {
        if (status != WakeWordStandbyStatus.LISTENING && status != WakeWordStandbyStatus.VERIFYING) {
            mutableBackend.value = WakeWordBackendState(WakeWordBackend.INACTIVE)
        }
        mutableStatus.value = status
    }

    fun cpuListening(fallback: Boolean, headset: Boolean = false) {
        mutableBackend.value = WakeWordBackendState(WakeWordBackend.CPU, fallback, headset)
        update(WakeWordStandbyStatus.LISTENING)
    }

    fun svaListening(arm: SvaArmResult, rejectedRearmMillis: Long?) {
        sva.update {
            it.copy(
                armed = it.armed + 1,
                modelLoads = it.modelLoads + if (arm.reused) 0 else 1,
                modelReuses = it.modelReuses + if (arm.reused) 1 else 0,
                modelReuseFallbacks = it.modelReuseFallbacks + if (arm.reuseFallback) 1 else 0,
                armMillisTotal = it.armMillisTotal + arm.millis,
                lastArmMillis = arm.millis,
                rejectedRearms = it.rejectedRearms + if (rejectedRearmMillis != null) 1 else 0,
                rejectedRearmMillisTotal = it.rejectedRearmMillisTotal + (rejectedRearmMillis ?: 0),
                lastRejectedRearmMillis = rejectedRearmMillis,
            )
        }
        mutableBackend.value = WakeWordBackendState(
            if (SvaDspSimulation.enabled()) WakeWordBackend.SIMULATED_DSP else WakeWordBackend.QUALCOMM_SVA,
        )
        update(WakeWordStandbyStatus.LISTENING)
    }

    fun svaCaptureStarted(triggerElapsedMs: Long, delayMs: Int, preambleMs: Int, keywordEndSamples: Int, confidence: Int) {
        sva.update { it.copy(captures = it.captures + 1, lastTriggerElapsedMs = triggerElapsedMs,
            lastCaptureDelayMs = delayMs, lastCapturePreambleMs = preambleMs, lastKeywordEndMs = keywordEndSamples / 16,
            lastDspConfidence = confidence, lastTriggerToFeedbackMs = null) }
        update(WakeWordStandbyStatus.VERIFYING)
    }

    fun svaFallback() { sva.update { it.copy(fallbacks = it.fallbacks + 1) } }

    /** Announce the request before waiting for the standby microphone to release. */
    suspend fun acquireInteractiveMicrophone(): Closeable = acquireInteractiveResource(microphone)

    /** Serialize headset-route requests around standby and explicit voice capture. */
    suspend fun acquireInteractiveCommunicationRoute(): Closeable = acquireInteractiveResource(communicationRoute)

    suspend fun <T> withStandbyCommunicationRoute(block: suspend () -> T): T =
        communicationRoute.withLock { standbyCommunicationRoute.withLock { block() } }

    /** Wait for the standby SCO request to be cleared before opening media audio. */
    suspend fun acquireMediaPlayback(): Closeable {
        val pause = pauseForPlayback()
        val owner = Any()
        try {
            standbyCommunicationRoute.lock(owner)
        } catch (failure: Throwable) {
            pause.close()
            throw failure
        }
        val closed = AtomicBoolean(false)
        return Closeable {
            if (closed.compareAndSet(false, true)) {
                standbyCommunicationRoute.unlock(owner)
                pause.close()
            }
        }
    }

    private suspend fun acquireInteractiveResource(resource: Mutex): Closeable {
        interactiveMicrophones.update { it + 1 }
        val owner = Any()
        try {
            resource.lock(owner)
        } catch (failure: Throwable) {
            interactiveMicrophones.update { it - 1 }
            throw failure
        }
        val closed = AtomicBoolean(false)
        return Closeable {
            if (closed.compareAndSet(false, true)) {
                resource.unlock(owner)
                interactiveMicrophones.update { it - 1 }
            }
        }
    }

    suspend fun <T> withInteractiveMicrophone(block: suspend () -> T): T =
        acquireInteractiveMicrophone().use { block() }

    /** Prevent the app's own synthesized speech from becoming a new wake invocation. */
    fun pauseForPlayback(): Closeable {
        playback.update { it + 1 }
        val closed = AtomicBoolean(false)
        return Closeable {
            if (closed.compareAndSet(false, true)) playback.update { it - 1 }
        }
    }

    fun verificationStarted(audioMs: Int, wakeAudioMs: Int) {
        diagnostics.update {
            it.copy(
                candidates = it.candidates + 1,
                lastCandidateElapsedMs = SystemClock.elapsedRealtime(),
                lastAudioMs = audioMs,
                lastWakeAudioMs = wakeAudioMs,
                lastFeedbackMs = null,
                lastHapticRequested = false,
                lastVerificationMs = 0,
                lastResult = WakeWordVerificationResult.PENDING,
                lastRetryAudioMs = 0,
            )
        }
        update(WakeWordStandbyStatus.VERIFYING)
    }

    fun verificationAudioCaptured(audioMs: Int) {
        diagnostics.update { it.copy(lastAudioMs = audioMs) }
    }

    fun verificationRetried(audioMs: Int) {
        diagnostics.update { it.copy(retries = it.retries + 1, lastRetryAudioMs = audioMs) }
    }

    fun confirmationFeedback(hapticRequested: Boolean) {
        diagnostics.update {
            it.copy(
                lastFeedbackMs = SystemClock.elapsedRealtime() - it.lastCandidateElapsedMs,
                lastHapticRequested = hapticRequested,
            )
        }
        if (mutableBackend.value.backend in setOf(WakeWordBackend.QUALCOMM_SVA, WakeWordBackend.SIMULATED_DSP)) {
            sva.update { it.copy(confirmations = it.confirmations + 1,
                lastTriggerToFeedbackMs = (SystemClock.elapsedRealtime() - it.lastTriggerElapsedMs).coerceAtLeast(0L)) }
        }
    }

    fun verificationFinished(result: WakeWordVerificationResult) {
        diagnostics.update {
            val accepted = result == WakeWordVerificationResult.CONFIRMED || result == WakeWordVerificationResult.BIASED_CONFIRMED
            it.copy(
                confirmed = it.confirmed + if (accepted) 1 else 0,
                rejected = it.rejected + if (result == WakeWordVerificationResult.REJECTED) 1 else 0,
                lastVerificationMs = SystemClock.elapsedRealtime() - it.lastCandidateElapsedMs,
                lastResult = result,
            )
        }
    }

    fun issue(detection: WakeWordDetection): String = tickets.issue(detection)
    fun consume(ticket: String): WakeWordDetection? = tickets.consume(ticket)
    fun discard(ticket: String? = null) = tickets.discard(ticket)
}

/** Only the latest private, unguessable ticket can deliver a recognized command to the composer. */
internal class WakeWordInvocationTickets(private val clock: () -> Long) {
    private data class Ticket(val id: String, val detection: WakeWordDetection, val expiresAt: Long)
    private var pending: Ticket? = null

    @Synchronized
    fun issue(detection: WakeWordDetection): String {
        val id = UUID.randomUUID().toString()
        pending = Ticket(id, detection, clock() + 15_000L)
        return id
    }

    @Synchronized
    fun consume(id: String): WakeWordDetection? {
        val ticket = pending ?: return null
        if (clock() >= ticket.expiresAt) {
            pending = null
            return null
        }
        if (ticket.id != id) return null
        pending = null
        return ticket.detection
    }

    @Synchronized
    fun discard(id: String? = null) {
        if (id == null || pending?.id == id) pending = null
    }
}
