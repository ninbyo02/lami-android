package io.github.ninbyo02.lami.infrared.atv

import java.io.IOException
import java.io.EOFException
import java.math.BigInteger
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

interface AtvPairing : AutoCloseable {
    fun start()
    fun finish(code: String): AtvConnection
    override fun close()
}

class AtvPairingCodeException : IOException("TVに表示された6桁の認証コードを確認してください。")

/**
 * Pure derivation from the publicly documented Polo message format, independently implemented.
 * RSA integers are unsigned big-endian magnitudes. The code's first byte checks the SHA-256 of
 * both public keys and its remaining two bytes. A typo is rejected before another TV request.
 * https://android.googlesource.com/platform/external/google-tv-pairing-protocol/+/refs/heads/master/proto/polo.proto
 * https://github.com/jkiddo/atvremote/blob/ab5a73b3c68d815df5b3ac8a96aa47fda66745da/pkg/v2/remote/pairing.go
 */
object AtvPairingSecret {
    fun derive(client: X509Certificate, server: X509Certificate, code: String): ByteArray {
        val value = code.trim().uppercase(Locale.ROOT)
        if (!value.matches(Regex("[0-9A-F]{6}"))) throw AtvPairingCodeException()
        val bytes = ByteArray(3) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val digest = MessageDigest.getInstance("SHA-256")
        for (certificate in listOf(client, server)) {
            val publicKey = certificate.publicKey as? RSAPublicKey
                ?: throw IOException("TVの認証方式に対応していません。")
            digest.update(unsigned(publicKey.modulus))
            digest.update(unsigned(publicKey.publicExponent))
        }
        digest.update(bytes, 1, 2)
        val secret = digest.digest()
        if (!MessageDigest.isEqual(byteArrayOf(secret[0]), byteArrayOf(bytes[0]))) throw AtvPairingCodeException()
        return secret
    }

    internal fun unsigned(value: BigInteger): ByteArray {
        require(value.signum() > 0)
        val encoded = value.toByteArray()
        return if (encoded.size > 1 && encoded[0] == 0.toByte()) encoded.copyOfRange(1, encoded.size) else encoded
    }
}

/**
 * A two-stage connection on pairing port 6467. No code, key, or microphone data is logged.
 * Closing from another thread interrupts a pending TLS/read operation. Only a validated secret
 * acknowledgment returns a connection suitable for persisting; this class never saves settings.
 */
class AtvPairingSession internal constructor(
    host: String,
    private val identity: AtvClientIdentity,
    private val clientName: String,
    private val socketProvider: ((SSLSocket) -> Unit) -> SSLSocket,
) : AtvPairing {
    constructor(host: String, identity: AtvClientIdentity, clientName: String = "LAMI") : this(
        host, identity, clientName,
        { created -> AtvTls.connect(host, 6467, identity, null, created) },
    )

    private val host = normalizeAtvHost(host)
    private val state = AtomicReference(State.NEW)
    private val socket = AtomicReference<SSLSocket?>(null)
    @Volatile private var serverCertificate: X509Certificate? = null
    @Volatile var tvName: String? = null
        private set

    init { require(clientName.isNotBlank() && clientName.length <= 80) }

    override fun start() {
        if (!state.compareAndSet(State.NEW, State.STARTING)) throw LocalPairingException("ペアリングを開始し直してください。")
        var phase = Phase.TV_CONNECTION
        try {
            val connected = socketProvider { created ->
                socket.set(created)
                if (state.get() == State.CLOSED) { created.close(); throw LocalPairingException("ペアリングを中止しました。") }
            }
            socket.compareAndSet(null, connected)
            requireActive()
            serverCertificate = AtvTls.peerCertificate(connected)
            phase = Phase.START_REQUEST
            tvName = exchange(10, AtvWire.encode(AtvWire.text(1, "atvremote"), AtvWire.text(2, clientName)), 11)
                .text(1)?.takeIf { it.isNotBlank() }
            val encoding = AtvWire.encode(AtvWire.int(1, 3), AtvWire.int(2, 6))
            phase = Phase.ENCODING_CHECK
            val options = exchange(20, AtvWire.encode(AtvWire.bytes(1, encoding), AtvWire.int(3, 1)), 20)
            val offered = options.messages(2)
            if (offered.isNotEmpty() && offered.none { it.int(1) == 3 && it.int(2) == 6 }) {
                throw LocalPairingException("TVの認証コード形式に対応していません。")
            }
            phase = Phase.CODE_DISPLAY
            exchange(30, AtvWire.encode(AtvWire.bytes(1, encoding), AtvWire.int(2, 1)), 31)
            if (!state.compareAndSet(State.STARTING, State.AWAITING_CODE)) throw LocalPairingException("ペアリングを中止しました。")
        } catch (error: Exception) {
            close()
            throw localFailure(error, phase)
        }
    }

    override fun finish(code: String): AtvConnection {
        if (!state.compareAndSet(State.AWAITING_CODE, State.FINISHING)) {
            throw LocalPairingException("TVに認証コードを表示してから入力してください。")
        }
        try {
            val server = serverCertificate ?: throw LocalPairingException("TVの認証情報を取得できませんでした。")
            val secret = AtvPairingSecret.derive(identity.certificate, server, code)
            val acknowledgment = exchange(40, AtvWire.encode(AtvWire.bytes(1, secret)), 41)
            // AOSP PairingSession.java explicitly permits implementations with no secret echo.
            // If a TV supplies the optional echo, verify it without logging either value.
            val echo = acknowledgment.bytes(1)
            if (echo != null && echo.isNotEmpty() && !MessageDigest.isEqual(secret, echo)) {
                throw LocalPairingException("TVのペアリング確認が一致しませんでした。接続を確認して再度お試しください。")
            }
            if (!state.compareAndSet(State.FINISHING, State.PAIRED)) throw LocalPairingException("ペアリングを中止しました。")
            val connection = AtvConnection(host, AtvTls.certificateSha256(server))
            socket.getAndSet(null)?.let { runCatching { it.close() } }
            return connection
        } catch (error: AtvPairingCodeException) {
            state.compareAndSet(State.FINISHING, State.AWAITING_CODE)
            throw error
        } catch (error: Exception) {
            close()
            throw localFailure(error, Phase.CODE_CONFIRM)
        }
    }

    override fun close() {
        state.set(State.CLOSED)
        socket.getAndSet(null)?.let { runCatching { it.close() } }
    }

    private fun exchange(field: Int, body: ByteArray, expected: Int): AtvWireMessage {
        requireActive()
        val active = socket.get() ?: throw LocalPairingException("ペアリング接続が終了しました。")
        AtvFrames.write(active.outputStream, AtvWire.encode(AtvWire.int(1, 2), AtvWire.int(2, 200), AtvWire.bytes(field, body)))
        val response = AtvFrames.read(active.inputStream) ?: throw EOFException()
        requireActive()
        val message = AtvWire.parse(response)
        if (message.int(1) != 2) throw LocalPairingException("TVのペアリング方式に対応していません。")
        when (message.int(2)) {
            200 -> Unit
            402 -> throw LocalPairingException("TVが認証コードを受け付けませんでした。もう一度ペアリングしてください。")
            else -> throw LocalPairingException("TVがペアリング要求を受け付けませんでした。TV画面を確認してください。")
        }
        val payloads = listOf(10, 11, 20, 30, 31, 40, 41).filter(message::has)
        if (payloads != listOf(expected)) throw LocalPairingException("TVから想定と異なるペアリング応答を受信しました。")
        return message.message(expected) ?: throw LocalPairingException("TVのペアリング応答を読めませんでした。")
    }

    private fun requireActive() {
        if (state.get() !in listOf(State.STARTING, State.FINISHING)) throw LocalPairingException("ペアリングを中止しました。")
    }

    private fun localFailure(error: Exception, phase: Phase): IOException {
        // Only this class's fixed messages are safe to display. Network/provider exception text
        // can contain remote data, addresses or credentials; retain it as a cause, never as UI text.
        val detail = when {
            error is LocalPairingException -> error.message.orEmpty()
            error.hasCause<SSLHandshakeException>() -> "TVとのTLS認証に失敗しました。スマホ側の認証鍵とTVの接続状態を確認してください。"
            error.hasCause<ConnectException>() -> "TVへの接続が受け付けられませんでした。TVのIPアドレスと電源、Android TV Remoteサービスを確認してください。"
            error.hasCause<UnknownHostException>() -> "TVの接続先を確認できませんでした。IPアドレスまたはホスト名を確認してください。"
            error.hasCause<NoRouteToHostException>() -> "TVへ到達できませんでした。TVの電源と同じWi-Fiへの接続を確認してください。"
            error.hasCause<SocketTimeoutException>() -> "TVとの通信がタイムアウトしました。TVの電源と同じWi-Fiへの接続を確認してください。"
            error.hasCause<EOFException>() -> "途中でTVとの接続が切れました。もう一度ペアリングしてください。"
            error.hasCause<SSLException>() -> "TVとの暗号化通信に失敗しました。もう一度ペアリングしてください。"
            error.hasCause<SocketException>() -> "TVとの通信が切断されました。TVの接続状態を確認してください。"
            error is IOException -> "TVとの通信に失敗しました。もう一度ペアリングしてください。"
            else -> "ペアリングを続行できませんでした。もう一度お試しください。"
        }
        return IOException("${phase.label}：$detail", error)
    }

    private inline fun <reified T : Throwable> Throwable.hasCause(): Boolean =
        generateSequence(this) { it.cause }.take(8).any { it is T }

    private class LocalPairingException(message: String) : IOException(message)

    private enum class Phase(val label: String) {
        TV_CONNECTION("TLS/TV接続"), START_REQUEST("開始要求"), ENCODING_CHECK("コード形式確認"),
        CODE_DISPLAY("コード表示要求"), CODE_CONFIRM("コード確認"),
    }

    private enum class State { NEW, STARTING, AWAITING_CODE, FINISHING, PAIRED, CLOSED }
}
