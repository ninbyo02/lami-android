package io.github.ninbyo02.lami.infrared.atv

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/** Pairing permits initial contact; every later control connection verifies the paired TV leaf. */
object AtvTls {
    fun connect(
        host: String,
        port: Int,
        identity: AtvClientIdentity,
        pin: String?,
        onSocketCreated: (SSLSocket) -> Unit = {},
    ): SSLSocket {
        val address = normalizeAtvHost(host)
        require(port in 1..65535)
        val factory = SSLContext.getInstance("TLS").apply {
            init(arrayOf(AtvClientKeyManager(identity)), arrayOf(AtvServerTrustManager(pin)), SecureRandom())
        }.socketFactory
        val socket = factory.createSocket() as SSLSocket
        try {
            // TLS 1.2 is supported by Remote v2 and avoids vendor-specific hardware RSA-PSS issues.
            require(socket.supportedProtocols.contains("TLSv1.2")) { "TLS 1.2を利用できません。" }
            socket.enabledProtocols = arrayOf("TLSv1.2")
            socket.soTimeout = 6_000
            socket.tcpNoDelay = true
            onSocketCreated(socket)
            socket.connect(InetSocketAddress(address, port), 6_000)
            socket.startHandshake()
            return socket
        } catch (error: Throwable) {
            runCatching { socket.close() }
            throw error
        }
    }

    fun peerCertificate(socket: SSLSocket): X509Certificate =
        socket.session.peerCertificates.firstOrNull() as? X509Certificate
            ?: throw IOException("TVの認証情報を取得できませんでした。")

    fun certificateSha256(certificate: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
}

/** TVs may ask for a client RSA certificate without listing a CA for their self-signed identities. */
internal class AtvClientKeyManager(private val identity: AtvClientIdentity) : X509ExtendedKeyManager() {
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
        if (keyType == "RSA") arrayOf(ALIAS) else null
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? =
        if (keyType?.any { it == "RSA" } == true) ALIAS else null
    override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
        if (keyType?.any { it == "RSA" } == true) ALIAS else null
    override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
        if (alias == ALIAS) arrayOf(identity.certificate) else null
    override fun getPrivateKey(alias: String?): PrivateKey? = if (alias == ALIAS) identity.privateKey else null
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? = null
    private companion object { const val ALIAS = "lami-android-tv-client" }
}

internal class AtvServerTrustManager(pin: String?) : X509TrustManager {
    private val expected: ByteArray? = pin?.let {
        require(it.matches(Regex("[0-9a-f]{64}"))) { "TVの認証情報が不正です。再度ペアリングしてください。" }
        ByteArray(32) { index -> it.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Client authentication is not supported by this trust manager")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val certificate = chain?.firstOrNull() ?: throw CertificateException("TVの認証情報がありません。")
        if (certificate.publicKey !is RSAPublicKey) throw CertificateException("TVの認証方式に対応していません。")
        if (expected != null && !MessageDigest.isEqual(expected,
                MessageDigest.getInstance("SHA-256").digest(certificate.encoded))) {
            throw CertificateException("TVの認証情報がペアリング時から変わりました。接続を確認し、再度ペアリングしてください。")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
