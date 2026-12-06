package io.github.ninbyo02.lami.infrared.atv

import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * One single-use PCM source. [stop] must unblock [read] and permanently prevent a later [start].
 * Closing releases all microphone resources; neither construction nor a read starts recording.
 */
interface AtvVoiceSource : AutoCloseable {
    fun start()
    fun read(buffer: ByteArray): Int
    fun stop()
}

/**
 * One explicitly requested Android TV voice utterance. No microphone is created until the TV
 * has accepted the voice protocol, and no queued or cancelled generation can restart recording.
 *
 * Ordinary release stops capture immediately, then may flush the final already-captured PCM
 * once and end the utterance. Cancellation closes the transport immediately and discards unsent
 * PCM. A write already in progress can finish, but there is no write queue or automatic retry.
 * Graceful release has a bounded drain period; after that deadline the transport is closed so a
 * stalled TLS write cannot keep the controller busy until an operating-system TCP timeout.
 * Busy stays true until microphone/transport cleanup has drained, with one onStopped per start.
 *
 * Callbacks run on the worker/calling thread. UI callers should marshal them to their main thread
 * and check [isListening] before displaying a delayed listening callback. Sources and transports
 * belong to one session only; their factories must return fresh instances.
 */
class AtvVoiceController internal constructor(
    private val transportFactory: () -> AtvVoiceTransport,
    private val sourceFactory: () -> AtvVoiceSource,
    private val onListening: () -> Unit,
    private val onFailure: (Throwable) -> Unit,
    private val onStopped: () -> Unit,
    private val executor: ExecutorService,
    private val stopTimeoutMillis: Long = 15_000L,
    private val onProcessing: () -> Unit = {},
    private val utteranceConfig: AtvUtteranceConfig? = null,
    private val onStartingVoice: () -> Unit = {},
) : AutoCloseable {
    constructor(
        transportFactory: () -> AtvVoiceTransport,
        sourceFactory: () -> AtvVoiceSource = { AndroidMicrophoneSource() },
        onListening: () -> Unit = {},
        onFailure: (Throwable) -> Unit,
        onStopped: () -> Unit = {},
        onProcessing: () -> Unit = {},
        endpointingEnabled: Boolean = true,
        onStartingVoice: () -> Unit = {},
    ) : this(transportFactory, sourceFactory, onListening, onFailure, onStopped,
        Executors.newSingleThreadExecutor { task -> Thread(task, "LamiAtvVoice").apply { isDaemon = true } },
        15_000L, onProcessing, if (endpointingEnabled) AtvUtteranceConfig() else null, onStartingVoice)

    private val lock = Any()
    private val stopScheduler = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "LamiAtvVoiceStop").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private var closed = false
    private var current: Session? = null

    init { require(stopTimeoutMillis > 0) { "The voice drain deadline must be positive." } }

    val isBusy: Boolean get() = synchronized(lock) { current != null }
    val isListening: Boolean get() = synchronized(lock) {
        current?.let { it.stopMode == null && it.listening } == true
    }
    val isProcessing: Boolean get() = synchronized(lock) {
        current?.let { it.stopMode == StopMode.FINISH && it.processing } == true
    }

    fun start(): Boolean {
        val session = synchronized(lock) {
            if (closed || current != null) return false
            Session(utteranceConfig?.let(::AtvUtteranceEndpoint)).also { current = it }
        }
        try {
            executor.execute { runSession(session) }
        } catch (error: Throwable) {
            finish(session, error)
        }
        return true
    }

    /** UP uses true; focus loss, lifecycle changes, cancellation and device changes use false. */
    fun stop(finishUtterance: Boolean = true) {
        val cleanup = synchronized(lock) {
            val session = current ?: return
            if (!finishUtterance) session.deadlineExpired = false
            // A cancel cannot later be upgraded into a flush by an arriving UP event.
            val next = if (finishUtterance && session.voiceBegun) StopMode.FINISH else StopMode.CANCEL
            if (session.stopMode != StopMode.CANCEL) session.stopMode = next
            if (session.stopMode == StopMode.FINISH && session.stopDeadline == null) {
                try {
                    session.stopDeadline = stopScheduler.schedule({ expireGracefulStop(session) },
                        stopTimeoutMillis, TimeUnit.MILLISECONDS)
                } catch (_: Exception) {
                    // A deadline that cannot be scheduled must fail closed rather than allowing
                    // an unbounded write. This never queues a replacement utterance or retry.
                    session.stopMode = StopMode.CANCEL
                }
            }
            if (session.stopMode == StopMode.CANCEL) cancelDeadlineLocked(session)
            session.listening = false
            StopResources(session.source, session.transport.takeIf { session.stopMode == StopMode.CANCEL })
        }
        // Do not hold the state lock while unblocking capture or network I/O.
        runCatching { cleanup.source?.stop() }
        runCatching { cleanup.transport?.close() }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        stop(finishUtterance = false)
        stopScheduler.shutdownNow()
        // Accepted queued work still runs its finally/notification. Never interrupt an audio read
        // without stopping its source first; the source contract makes that read return promptly.
        executor.shutdown()
    }

    private fun runSession(session: Session) {
        var transport: AtvVoiceTransport? = null
        var source: AtvVoiceSource? = null
        var failure: Throwable? = null
        var tail: ByteArray? = null
        try {
            if (!isActive(session)) return
            transport = transportFactory()
            if (!publishTransport(session, transport)) return
            transport.connect()
            if (!isActive(session)) return
            onStartingVoice()
            if (!isActive(session)) return
            transport.beginVoice()
            if (!markVoiceBegun(session)) return
            if (!voiceStillActive(session, transport)) return
            source = sourceFactory()
            if (!publishSource(session, source)) return
            // stop-before-start is part of AtvVoiceSource's contract, covering the gap between
            // publishing the source and entering start() without blocking the UI on native start.
            source.start()
            if (markListening(session)) onListening()
            tail = capture(session, transport, source)
        } catch (error: Throwable) {
            if (!isCancelled(session)) failure = error
        } finally {
            synchronized(lock) { session.listening = false }
            runCatching { source?.stop() }.exceptionOrNull()?.let { if (failure == null && !isCancelled(session)) failure = it }
            runCatching { source?.close() }.exceptionOrNull()?.let { if (failure == null && !isCancelled(session)) failure = it }
            session.endpoint?.close()
            if (session.voiceBegun && failure == null && shouldFlush(session)) {
                runCatching {
                    if (markProcessing(session)) onProcessing()
                    if (maySend(session)) {
                        tail?.let { flushTail(session, checkNotNull(transport), it) }
                        if (maySend(session)) transport?.finishVoice()
                    }
                }.exceptionOrNull()?.let {
                    val normalTvEnd = transport?.isVoiceActive == false && transport?.failure == null &&
                        session.endpoint?.isSpeechConfirmed == true
                    if (failure == null && !isCancelled(session) && !normalTvEnd) failure = it
                }
            }
            tail?.fill(0)
            runCatching { transport?.close() }.exceptionOrNull()?.let { if (failure == null && !isCancelled(session)) failure = it }
            finish(session, failure)
        }
    }

    private fun capture(session: Session, transport: AtvVoiceTransport, source: AtvVoiceSource): ByteArray? {
        val readBuffer = ByteArray(READ_BYTES)
        val pending = ByteArray(CHUNK_BYTES + READ_BYTES)
        var used = 0
        try {
            while (isActive(session)) {
                if (!voiceStillActive(session, transport)) return null
                val count = try { source.read(readBuffer) } catch (error: Throwable) {
                    if (!isActive(session)) break else throw error
                }
                if (isCancelled(session)) return null
                if (!voiceStillActive(session, transport)) return null
                if (count <= 0) {
                    if (!isActive(session)) break
                    throw IOException("スマホのマイクから音声を取得できませんでした。")
                }
                if (count > readBuffer.size || count % 2 != 0) throw IOException("マイクの音声形式を確認できませんでした。")
                val endpoint = session.endpoint?.accept(readBuffer, count)
                if (endpoint?.endReason == AtvUtteranceEnd.NO_SPEECH) {
                    throw IOException("声を確認できなかったため音声入力を終了しました。もう一度お試しください。")
                }
                if (endpoint?.endReason != null) stop(finishUtterance = true)
                if (isCancelled(session)) return null
                readBuffer.copyInto(pending, used, 0, count)
                used += count
                if (used >= CHUNK_BYTES && isActive(session)) {
                    val captured = pending.copyOf(CHUNK_BYTES)
                    val remaining = used - CHUNK_BYTES
                    pending.copyInto(pending, 0, CHUNK_BYTES, used)
                    used = remaining
                    try { if (maySend(session)) transport.sendAudio(captured) } finally { captured.fill(0) }
                }
            }
            return if (used > 0 && shouldFlush(session) && transport.isVoiceActive) pending.copyOf(used) else null
        } finally {
            readBuffer.fill(0)
            pending.fill(0)
        }
    }

    private fun flushTail(session: Session, transport: AtvVoiceTransport, tail: ByteArray) {
        var offset = 0
        while (offset < tail.size && maySend(session) && transport.isVoiceActive) {
            val count = minOf(CHUNK_BYTES, tail.size - offset)
            val captured = ByteArray(CHUNK_BYTES)
            tail.copyInto(captured, 0, offset, offset + count)
            try { if (maySend(session)) transport.sendAudio(captured) } finally { captured.fill(0) }
            offset += count
        }
    }

    private fun publishTransport(session: Session, transport: AtvVoiceTransport): Boolean = synchronized(lock) {
        if (current !== session || session.stopMode != null || closed) false
        else { session.transport = transport; true }
    }

    private fun voiceStillActive(session: Session, transport: AtvVoiceTransport): Boolean {
        if (transport.isVoiceActive) return true
        transport.failure?.let { throw it }
        if (session.endpoint != null && !session.endpoint.isSpeechConfirmed) {
            throw IOException("TVの音声受付が終了しました。もう一度お試しください。")
        }
        return false
    }

    private fun markVoiceBegun(session: Session): Boolean = synchronized(lock) {
        if (current !== session || session.stopMode != null || closed) false
        else { session.voiceBegun = true; true }
    }

    private fun publishSource(session: Session, source: AtvVoiceSource): Boolean = synchronized(lock) {
        if (current !== session || session.stopMode != null || closed) false
        else { session.source = source; true }
    }

    private fun markListening(session: Session): Boolean = synchronized(lock) {
        if (current !== session || session.stopMode != null || closed) false
        else { session.listening = true; true }
    }

    private fun markProcessing(session: Session): Boolean = synchronized(lock) {
        if (current !== session || session.stopMode != StopMode.FINISH || closed || session.processing) false
        else { session.processing = true; true }
    }

    private fun isActive(session: Session): Boolean = synchronized(lock) {
        current === session && session.stopMode == null && !closed
    }

    private fun isCancelled(session: Session): Boolean = synchronized(lock) {
        current !== session || session.stopMode == StopMode.CANCEL || closed
    }

    private fun shouldFlush(session: Session): Boolean = synchronized(lock) {
        current === session && session.stopMode == StopMode.FINISH && !closed
    }

    private fun maySend(session: Session): Boolean = synchronized(lock) {
        current === session && session.stopMode != StopMode.CANCEL && !closed
    }

    private fun finish(session: Session, failure: Throwable?) {
        var reportedFailure = failure
        val notify = synchronized(lock) {
            if (current !== session || session.notified) false
            else {
                if (session.deadlineExpired) reportedFailure = IOException(
                    "TVへの音声送信の終了がタイムアウトしました。もう一度お試しください。")
                cancelDeadlineLocked(session)
                session.notified = true; current = null; true
            }
        }
        if (!notify) return
        try { reportedFailure?.let(onFailure) } finally { onStopped() }
    }

    private fun expireGracefulStop(session: Session) {
        val cleanup = synchronized(lock) {
            if (current !== session || session.notified || session.stopMode != StopMode.FINISH) return
            session.stopDeadline = null
            session.stopMode = StopMode.CANCEL
            session.deadlineExpired = true
            session.listening = false
            StopResources(session.source, session.transport)
        }
        // Source capture was already stopped by UP. Close the socket first here, independently
        // of the blocked worker, to release a stalled sendAudio()/endVoice() immediately.
        runCatching { cleanup.transport?.close() }
        runCatching { cleanup.source?.stop() }
    }

    private fun cancelDeadlineLocked(session: Session) {
        session.stopDeadline?.cancel(false)
        session.stopDeadline = null
    }

    private enum class StopMode { FINISH, CANCEL }
    private class Session(val endpoint: AtvUtteranceEndpoint?) {
        var stopMode: StopMode? = null
        var voiceBegun = false
        var listening = false
        var processing = false
        var notified = false
        var transport: AtvVoiceTransport? = null
        var source: AtvVoiceSource? = null
        var stopDeadline: ScheduledFuture<*>? = null
        var deadlineExpired = false
    }
    private data class StopResources(val source: AtvVoiceSource?, val transport: AtvVoiceTransport?)

    private companion object {
        const val READ_BYTES = 320 // 20 ms, PCM16 mono at 8 kHz
        const val CHUNK_BYTES = 20 * 1024
    }
}
