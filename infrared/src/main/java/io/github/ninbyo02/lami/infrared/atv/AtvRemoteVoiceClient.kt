package io.github.ninbyo02.lami.infrared.atv

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/** One explicitly requested TV voice session. These methods never acquire a microphone. */
interface AtvVoiceTransport : AutoCloseable {
    fun connect()
    fun beginVoice()
    fun sendAudio(pcm: ByteArray)
    fun endVoice()
    /** Complete one utterance; simple transports may finish immediately. */
    fun finishVoice() { endVoice() }
    val isVoiceActive: Boolean
    val failure: Throwable? get() = null
}

/** Injectable, already TLS-authenticated stream pair used by optical/microphone-free tests. */
internal interface AtvVoiceChannel : AutoCloseable {
    val input: InputStream
    val output: OutputStream
}

/**
 * Android TV Remote v2 voice transport, independent from Sony's REST text input and infrared.
 *
 * The connection has one reader and synchronous serialized writes: no unbounded audio queue.
 * A successful begin requires TV support, the search-key exchange, and writing the TV's session
 * ID back before any PCM is accepted. Only a pending client request can activate a session.
 * Close invalidates the generation before closing even a TLS connection still being opened.
 *
 * Interoperability facts: androidtvremote2 remote.py / remotemessage.proto, Apache-2.0,
 * https://github.com/tronikos/androidtvremote2/tree/f49cf04703af1565e6216f1fc095b7d0477ca4a4
 * Payload is signed PCM16 mono at 8 kHz, carrying session_id field 1 and samples field 2.
 */
class AtvRemoteVoiceClient internal constructor(
    private val channelFactory: ((AutoCloseable) -> Unit) -> AtvVoiceChannel,
    private val readyTimeoutMillis: Long,
    private val voiceTimeoutMillis: Long,
    private val idleTimeoutMillis: Long = 16_000,
    private val finishTimeoutMillis: Long = 6_000,
    private val finishGraceMillis: Long = 3_000,
    private val silenceIntervalMillis: Long = 1_280,
    private val onProtocolEvent: (String) -> Unit = {},
    private val inputSettleMillis: Long = 0,
) : AtvVoiceTransport {
    /**
     * Optional diagnostics contain only fixed stage names, top-level tags and protocol integers.
     * The observer runs on the caller/reader thread and must return promptly; bound any collector.
     * It receives no payload bytes, text, app names, credentials or microphone data.
     */
    constructor(connection: AtvConnection, identity: AtvClientIdentity, onProtocolEvent: (String) -> Unit = {}) : this(
        channelFactory = { opening ->
            val socket = AtvTls.connect(connection.host, 6466, identity,
                connection.serverCertificateSha256, onSocketCreated = { opening(it) })
            socket.soTimeout = 1_000
            socket.tcpNoDelay = true
            object : AtvVoiceChannel {
                override val input: InputStream get() = socket.inputStream
                override val output: OutputStream get() = socket.outputStream
                override fun close() = socket.close()
            }
        },
        readyTimeoutMillis = 10_000,
        voiceTimeoutMillis = 8_000,
        onProtocolEvent = onProtocolEvent,
        inputSettleMillis = 1_500,
    )

    private enum class State { NEW, CONNECTING, READY, CLOSED }
    private val stateLock = Object()
    private val writeLock = Any()
    private var state = State.NEW
    private var generation = 0L
    private var opening: AutoCloseable? = null
    private var channel: AtvVoiceChannel? = null
    private var connectionFailure: IOException? = null
    private var configured = false
    private var activeAcknowledged = false
    private var activeFeatures = 0
    private var voiceRequest = 0L
    private var pendingVoiceRequest: Long? = null
    private var activationSentVoiceRequest: Long? = null
    private var acknowledgedVoiceRequest: Long? = null
    private var activeVoiceSession: Int? = null
    private var normallyEndedVoiceSession: Int? = null
    private var endOfSpeechVoiceSession: Int? = null
    private var finishingVoiceRequest: Long? = null
    private var lastActivityNanos = System.nanoTime()
    private var firstReadyNanos: Long? = null

    init {
        require(readyTimeoutMillis > 0 && voiceTimeoutMillis > 0 && idleTimeoutMillis > 0 &&
            finishTimeoutMillis > 0 && finishGraceMillis >= 0 && silenceIntervalMillis > 0 && inputSettleMillis >= 0)
    }

    override val isVoiceActive: Boolean get() = synchronized(stateLock) {
        state == State.READY && activeVoiceSession != null
    }

    override val failure: Throwable? get() = synchronized(stateLock) { connectionFailure }

    override fun connect() {
        val token = synchronized(stateLock) {
            if (state != State.NEW) throw IOException("TV音声接続は既に開始済みか終了しています。")
            state = State.CONNECTING
            ++generation
        }
        try {
            protocolEvent("connect_start")
            val connected = channelFactory { candidate ->
                val accepted = synchronized(stateLock) {
                    if (state == State.CONNECTING && generation == token) {
                        opening = candidate
                        true
                    } else false
                }
                if (!accepted) {
                    runCatching { candidate.close() }
                    throw closedError()
                }
            }
            val accepted = synchronized(stateLock) {
                if (state == State.CONNECTING && generation == token) {
                    channel = connected
                    lastActivityNanos = System.nanoTime()
                    true
                } else false
            }
            if (!accepted) {
                runCatching { connected.close() }
                throw closedError()
            }
            protocolEvent("tls_connected")
            Thread({ readMessages(connected, token) }, "LamiAtvVoiceReader").apply {
                isDaemon = true
                start()
            }
            awaitState(readyTimeoutMillis, "TVの音声接続の準備がタイムアウトしました。") {
                state == State.READY
            }
            protocolEvent("ready")
        } catch (error: Exception) {
            val reported = asConnectionError(error)
            terminate(reported)
            throw reported
        }
    }

    override fun beginVoice() {
        val request = synchronized(stateLock) {
            ensureReadyLocked()
            if (activeVoiceSession != null || pendingVoiceRequest != null) {
                throw IOException("TVの音声入力は既に開始されています。")
            }
            normallyEndedVoiceSession = null
            endOfSpeechVoiceSession = null
            activationSentVoiceRequest = null
            (++voiceRequest).also { pendingVoiceRequest = it }
        }
        try {
            awaitInputSettled(request)
            write(AtvWire.encode(AtvWire.nested(10, AtvWire.int(1, 84), AtvWire.int(2, 3))),
                "tx field=10 keycode=84 direction=3") {
                if (pendingVoiceRequest != request) throw closedError()
                // Only this activation may authorize the following TV voice session.
                // A physical remote's unsolicited begin during settling is ignored.
                activationSentVoiceRequest = request
            }
            awaitState(voiceTimeoutMillis, "TVには接続できましたが、音声入力の開始応答がありませんでした。TV画面と音声機能を確認してください。") {
                acknowledgedVoiceRequest == request
            }
            protocolEvent("voice_started")
        } catch (error: Exception) {
            protocolEvent("voice_begin_failed")
            val reported = asConnectionError(error)
            terminate(reported)
            throw reported
        }
    }

    private fun awaitInputSettled(request: Long) {
        synchronized(stateLock) {
            val deadline = (firstReadyNanos ?: throw closedError()) + TimeUnit.MILLISECONDS.toNanos(inputSettleMillis)
            while (true) {
                ensureReadyLocked()
                if (pendingVoiceRequest != request) throw closedError()
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return
                try { TimeUnit.NANOSECONDS.timedWait(stateLock, remaining) } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("TVの音声入力を中止しました。", error)
                }
            }
        }
    }

    /**
     * Synchronous backpressure. A call accepts at most 64 KiB of even-length PCM; messages are
     * split at 20 KiB, and every short piece (including the final one) is zero-padded to 20 KiB.
     * Padding is transport compatibility, never a retry or a new voice session.
     * PCM captured just before a matching normal TV end is discarded without failing the session.
     */
    override fun sendAudio(pcm: ByteArray) {
        if (pcm.size > MAX_AUDIO_INPUT_BYTES || pcm.size % 2 != 0) {
            throw IOException("TVへ送る音声データの形式または長さが不正です。")
        }
        val session = synchronized(stateLock) {
            ensureReadyLocked()
            if (activeVoiceSession == null && normallyEndedVoiceSession != null) return
            VoiceSession(activeVoiceSession ?: throw IOException("TVの音声入力は終了しています。"), voiceRequest)
        }
        try {
            sendSessionAudio(session, pcm.copyOf())
        } catch (_: VoiceEndedNormally) {
            // The reader accepted the TV's normal end while this captured chunk waited to write.
            // There is no retry, payload, connection failure, or replacement utterance.
            return
        } catch (error: Exception) {
            val reported = asConnectionError(error)
            terminate(reported)
            throw reported
        }
    }

    /**
     * Sony/Sharp interoperability reports found that immediate end can cancel recognition.
     * Once capture stops, stream bounded silence until the matching TV end-of-speech hint,
     * allow a short recognition grace period, then end only this request. No search is retried.
     * The caller's drain watchdog must close a socket whose synchronous write stalls.
     * https://github.com/tronikos/androidtvremote2/issues/49
     * https://github.com/tronikos/androidtvremote2/issues/51
     */
    override fun finishVoice() {
        val session = synchronized(stateLock) {
            if (state == State.CLOSED) { connectionFailure?.let { throw it }; return }
            val id = activeVoiceSession ?: return
            if (finishingVoiceRequest == voiceRequest) return
            VoiceSession(id, voiceRequest).also { finishingVoiceRequest = it.request }
        }
        try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(finishTimeoutMillis)
            val silence = ByteArray(MAX_AUDIO_PAYLOAD_BYTES)
            while (synchronized(stateLock) {
                    sessionActiveLocked(session) && endOfSpeechVoiceSession != session.id && System.nanoTime() < deadline
                }) {
                sendSessionAudio(session, silence)
                waitForSession(session, minOf(deadline,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(silenceIntervalMillis)), stopAtEos = true)
            }
            val heardEnd = synchronized(stateLock) {
                sessionActiveLocked(session) && endOfSpeechVoiceSession == session.id
            }
            if (heardEnd) waitForSession(session,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(finishGraceMillis), stopAtEos = false)
            endVoice(session)
        } catch (_: VoiceEndedNormally) {
            return
        } catch (error: Exception) {
            val reported = asConnectionError(error)
            terminate(reported)
            throw reported
        } finally {
            synchronized(stateLock) {
                if (finishingVoiceRequest == session.request) finishingVoiceRequest = null
            }
        }
    }

    private fun sendSessionAudio(session: VoiceSession, snapshot: ByteArray) {
        var offset = 0
        while (offset < snapshot.size) {
            val limit = minOf(offset + MAX_AUDIO_PAYLOAD_BYTES, snapshot.size)
            val piece = snapshot.copyOfRange(offset, limit).let {
                if (it.size < MAX_AUDIO_PAYLOAD_BYTES) it.copyOf(MAX_AUDIO_PAYLOAD_BYTES) else it
            }
            write(AtvWire.encode(AtvWire.nested(31,
                AtvWire.int(1, session.id), AtvWire.bytes(2, piece))), "tx field=31 session=${session.id}") {
                ensureReadyLocked()
                if (voiceRequest != session.request) throw VoiceEndedNormally()
                if (activeVoiceSession != session.id) {
                    if (normallyEndedVoiceSession == session.id) throw VoiceEndedNormally()
                    throw IOException("TVの音声入力は終了しています。")
                }
            }
            offset = limit
        }
    }

    private fun sessionActiveLocked(session: VoiceSession): Boolean {
        if (state == State.CLOSED) { connectionFailure?.let { throw it }; return false }
        return activeVoiceSession == session.id && voiceRequest == session.request
    }

    private fun waitForSession(session: VoiceSession, deadline: Long, stopAtEos: Boolean) {
        synchronized(stateLock) {
            while (sessionActiveLocked(session) && !(stopAtEos && endOfSpeechVoiceSession == session.id)) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return
                try { TimeUnit.NANOSECONDS.timedWait(stateLock, remaining) } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("TVの音声入力の終了待ちを中止しました。", error)
                }
            }
        }
    }

    /** End once, after an in-flight synchronous payload. Further payloads cannot start. */
    override fun endVoice() = endVoice(null)

    private fun endVoice(expected: VoiceSession?) {
        try {
            synchronized(writeLock) {
                val ending = synchronized(stateLock) {
                    if (state == State.CLOSED || activeVoiceSession == null) return
                    if (expected != null && !sessionActiveLocked(expected)) return
                    val id = activeVoiceSession!!
                    activeVoiceSession = null
                    pendingVoiceRequest = null
                    activationSentVoiceRequest = null
                    stateLock.notifyAll()
                    id to (channel ?: throw closedError())
                }
                AtvFrames.write(ending.second.output,
                    AtvWire.encode(AtvWire.nested(32, AtvWire.int(1, ending.first))))
                synchronized(stateLock) { lastActivityNanos = System.nanoTime() }
                protocolEvent("tx field=32 session=${ending.first}")
            }
        } catch (error: Exception) {
            val reported = asConnectionError(error)
            terminate(reported)
            throw reported
        }
    }

    override fun close() = terminate(null)

    private fun readMessages(connected: AtvVoiceChannel, token: Long) {
        try {
            while (synchronized(stateLock) { state != State.CLOSED && generation == token }) {
                val bytes = try {
                    AtvFrames.read(connected.input)
                } catch (_: SocketTimeoutException) {
                    val idle = synchronized(stateLock) { System.nanoTime() - lastActivityNanos }
                    if (idle >= TimeUnit.MILLISECONDS.toNanos(idleTimeoutMillis)) {
                        throw IOException("TVの音声接続から応答がありません。")
                    }
                    continue
                } ?: throw IOException("TVとの音声接続が切断されました。")
                if (bytes.isEmpty()) throw IOException("TVの音声接続の応答が不正です。")
                synchronized(stateLock) { lastActivityNanos = System.nanoTime() }
                handleMessage(AtvWire.parse(bytes), token)
            }
        } catch (error: Exception) {
            terminate(asConnectionError(error))
        }
    }

    private fun handleMessage(message: AtvWireMessage, token: Long) {
        synchronized(stateLock) { if (state == State.CLOSED || generation != token) return }
        // The documented wrapper's tags currently end at 90. Inspect tag presence only, even
        // for unknown/IME fields: never decode their text, app identity, or arbitrary payload.
        val tags = (1..128).filter(message::has)
        protocolEvent("rx fields=" + tags.takeIf { it.isNotEmpty() }?.joinToString(",").orEmpty().ifEmpty { "other" })
        // Optional diagnostic parsing is deliberately isolated from protocol decisions. Do not
        // expose package strings or field text; report just one exact allowlisted app predicate.
        if (message.has(20)) runCatching {
            message.message(20)?.message(1)?.text(12)
        }.getOrNull()?.let { packageName ->
            protocolEvent("rx_ime foreground_google_katniss=" + if (packageName == "com.google.android.katniss") "1" else "0")
        }
        if (listOf(1, 2, 3, 8, 30, 31, 32, 40).count(message::has) > 1) {
            throw IOException("TVの音声接続に複数の制御応答が混在しています。")
        }
        when {
            message.has(1) -> {
                val config = message.message(1) ?: throw invalidResponse()
                val supported = config.int(1) ?: 0
                protocolEvent("rx_configure features=$supported")
                runCatching { config.message(2)?.text(6) }.getOrNull()?.let { version ->
                    if (version.length <= 64 && version.matches(Regex("[0-9]+(?:\\.[0-9]+)*"))) {
                        protocolEvent("rx_service_version version=$version")
                    }
                }
                if (supported < 0 || supported and FEATURE_KEY == 0 || supported and FEATURE_VOICE == 0) {
                    throw IOException("このTVのAndroid TV Remoteサービスは音声入力に対応していません。")
                }
                val features = synchronized(stateLock) {
                    if (configured) throw invalidResponse()
                    configured = true
                    (supported and REQUESTED_FEATURES).also { activeFeatures = it }
                }
                write(AtvWire.encode(AtvWire.nested(1,
                    AtvWire.int(1, features),
                    AtvWire.nested(2, AtvWire.text(1, "LAMI Android Remote"), AtvWire.text(2, "LAMI"),
                        AtvWire.int(3, 1), AtvWire.text(4, "1"),
                        AtvWire.text(5, "io.github.ninbyo02.lami"), AtvWire.text(6, "1.0")))),
                    "tx field=1 features=$features")
            }
            message.has(2) -> {
                val features = synchronized(stateLock) {
                    if (!configured) throw invalidResponse()
                    activeFeatures
                }
                val offered = message.message(2)?.int(1) // Validate without interpreting the server's mask.
                protocolEvent("rx_active features=${offered ?: 0}")
                write(AtvWire.encode(AtvWire.nested(2, AtvWire.int(1, features))), "tx field=2 features=$features")
                synchronized(stateLock) { activeAcknowledged = true }
            }
            message.has(3) -> throw IOException("TVが音声接続の要求を受け付けませんでした。")
            message.has(8) -> {
                val ping = message.message(8) ?: throw invalidResponse()
                val value = ping.int(1) ?: 0
                write(AtvWire.encode(AtvWire.nested(9, AtvWire.int(1, value))), "tx field=9")
            }
            message.has(30) -> {
                val request = synchronized(stateLock) {
                    pendingVoiceRequest?.takeIf { activationSentVoiceRequest == it }
                } ?: return
                val begin = message.message(30) ?: throw invalidResponse()
                // Proto3 omits scalar zero; session zero is valid, while negative IDs are not.
                val id = begin.int(1) ?: 0
                if (id < 0) throw invalidResponse()
                protocolEvent("rx_begin session=$id")
                write(AtvWire.encode(AtvWire.nested(30, AtvWire.int(1, id))), "tx field=30 session=$id") {
                    if (pendingVoiceRequest != request) throw closedError()
                }
                synchronized(stateLock) {
                    if (state != State.CLOSED && generation == token && pendingVoiceRequest == request) {
                        activeVoiceSession = id
                        pendingVoiceRequest = null
                        activationSentVoiceRequest = null
                        acknowledgedVoiceRequest = request
                        stateLock.notifyAll()
                    }
                }
            }
            message.has(31) -> {
                val payload = message.message(31) ?: throw invalidResponse()
                val id = payload.int(1) ?: 0
                if (id < 0) throw invalidResponse()
                protocolEvent("rx_voice_payload session=$id")
                val samples = payload.bytes(2)
                synchronized(stateLock) {
                    if (activeVoiceSession == id && (samples == null || samples.isEmpty())) {
                        endOfSpeechVoiceSession = id
                        stateLock.notifyAll()
                    }
                }
            }
            message.has(32) -> {
                val end = message.message(32) ?: throw invalidResponse()
                val id = end.int(1) ?: 0
                if (id < 0) throw invalidResponse()
                protocolEvent("rx_end session=$id")
                synchronized(stateLock) {
                    if (activeVoiceSession == id) {
                        activeVoiceSession = null
                        normallyEndedVoiceSession = id
                        stateLock.notifyAll()
                    }
                }
            }
            message.has(40) -> {
                val start = message.message(40) ?: throw invalidResponse()
                val powered = start.int(1) ?: 0
                if (powered !in 0..1) throw invalidResponse()
                protocolEvent("rx_start powered=$powered")
                synchronized(stateLock) {
                    if (state == State.CLOSED || generation != token) return
                    if (!configured || !activeAcknowledged) throw invalidResponse()
                    // Later power/start notifications must not restart the virtual-input settle.
                    if (firstReadyNanos == null) firstReadyNanos = System.nanoTime()
                    state = State.READY
                    stateLock.notifyAll()
                }
            }
            // Volume, IME, app notifications and newer optional fields do not start audio.
        }
    }

    /** The assertion executes with stateLock held immediately before the serialized write. */
    private fun write(payload: ByteArray, event: String? = null, assertion: () -> Unit = {}) {
        synchronized(writeLock) {
            val output = synchronized(stateLock) {
                if (state == State.CLOSED) throw connectionFailure ?: closedError()
                assertion()
                channel?.output ?: throw closedError()
            }
            AtvFrames.write(output, payload)
            synchronized(stateLock) { lastActivityNanos = System.nanoTime() }
            event?.let(::protocolEvent)
        }
    }

    private fun protocolEvent(value: String) {
        // Diagnostic failures cannot alter transport state or trigger retries. Fixed strings and
        // numbers are assembled by this class; never pass exceptions or decoded string fields.
        runCatching { onProtocolEvent(value) }
    }

    private fun awaitState(timeoutMillis: Long, timeoutMessage: String, satisfied: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        synchronized(stateLock) {
            while (!satisfied()) {
                if (state == State.CLOSED) throw connectionFailure ?: closedError()
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) throw IOException(timeoutMessage)
                try {
                    TimeUnit.NANOSECONDS.timedWait(stateLock, remaining)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("TVの音声接続を中止しました。", error)
                }
            }
        }
    }

    private fun ensureReadyLocked() {
        if (state != State.READY) throw connectionFailure ?: IOException("TVとの音声接続が準備できていません。")
    }

    private fun terminate(error: IOException?) {
        val closing = synchronized(stateLock) {
            if (state == State.CLOSED) return
            connectionFailure = error
            state = State.CLOSED
            ++generation
            pendingVoiceRequest = null
            activationSentVoiceRequest = null
            acknowledgedVoiceRequest = null
            activeVoiceSession = null
            normallyEndedVoiceSession = null
            endOfSpeechVoiceSession = null
            finishingVoiceRequest = null
            stateLock.notifyAll()
            listOfNotNull(channel, opening).also { channel = null; opening = null }
        }
        protocolEvent(if (error == null) "closed" else "closed_failure")
        // Closing the raw opening socket also interrupts TLS/read/write without waiting on writeLock.
        closing.forEach { runCatching { it.close() } }
    }

    private fun asConnectionError(error: Exception): IOException = error as? IOException
        ?: IOException("TVとの音声接続でエラーが発生しました。", error)

    private fun invalidResponse() = IOException("TVの音声接続の応答が不正です。")
    private fun closedError() = IOException("TVとの音声接続は終了しています。")
    private class VoiceEndedNormally : Exception()
    private data class VoiceSession(val id: Int, val request: Long)

    companion object {
        private const val FEATURE_KEY = 2
        private const val FEATURE_VOICE = 8
        // Match the reference's IME + voice negotiation; keep only TV-offered capabilities.
        private const val REQUESTED_FEATURES = 1 or FEATURE_KEY or 4 or FEATURE_VOICE or 32 or 64 or 512
        private const val MAX_AUDIO_PAYLOAD_BYTES = 20 * 1024
        private const val MAX_AUDIO_INPUT_BYTES = 64 * 1024
    }
}
