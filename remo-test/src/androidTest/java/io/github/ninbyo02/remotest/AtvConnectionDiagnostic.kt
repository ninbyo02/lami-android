package io.github.ninbyo02.remotest

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import io.github.ninbyo02.lami.infrared.atv.AtvIdentityStore
import io.github.ninbyo02.lami.infrared.atv.AtvConnectionStore
import io.github.ninbyo02.lami.infrared.atv.AtvPairingSession
import io.github.ninbyo02.lami.infrared.atv.AtvRemoteVoiceClient
import io.github.ninbyo02.lami.infrared.atv.AtvTls
import java.security.Signature
import javax.crypto.Cipher

/** Explicit diagnostic. Voice-start mode injects one SEARCH only; no microphone or PCM is used. */
class AtvConnectionDiagnostic : Instrumentation() {
    private var request = Bundle()
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        request = arguments?.let(::Bundle) ?: Bundle()
        start()
    }

    override fun onStart() {
        val result = Bundle()
        result.putBoolean("connected", false)
        val trace = mutableListOf<String>()
        val started = android.os.SystemClock.elapsedRealtime()
        var stage = "arguments"
        try {
            require(targetContext.packageName == "io.github.ninbyo02.lami")
            val displayCode = request.getString("confirmPairingDisplay") == "true"
            val controlOnly = request.getString("controlOnly") == "true"
            val voiceStart = request.getString("confirmVoiceStart") == "true"
            require(listOf(request.getString("tlsOnly") == "true", displayCode, controlOnly, voiceStart).count { it } == 1)
            result.putBoolean("search_sent", false)
            result.putBoolean("microphone_started", false)
            result.putBoolean("audio_sent", false)
            val host = requireNotNull(request.getString("host"))
            stage = "identity"
            val identity = AtvIdentityStore(targetContext).get()
            result.putBoolean("private_key_non_exportable", identity.privateKey.encoded == null)
            for (algorithm in listOf("NONEwithRSA", "RSA/ECB/PKCS1Padding", "RSA/ECB/NoPadding")) {
                result.putString("raw_sign_$algorithm", try {
                    if (algorithm == "NONEwithRSA") {
                        Signature.getInstance(algorithm).apply {
                            initSign(identity.privateKey)
                            update(ByteArray(32) { 1 })
                        }.sign()
                    } else {
                        Cipher.getInstance(algorithm).apply {
                            init(Cipher.ENCRYPT_MODE, identity.privateKey)
                        }.doFinal(ByteArray(32) { 1 })
                    }
                    "OK"
                } catch (error: Exception) {
                    generateSequence<Throwable>(error) { it.cause }.take(5)
                        .joinToString(" -> ") { "${it.javaClass.simpleName}: ${it.message.orEmpty().take(400)}" }
                })
            }
            stage = "tls"
            AtvTls.connect(host, 6467, identity, null).use { socket ->
                result.putString("tls_protocol", socket.session.protocol)
                result.putString("cipher", socket.session.cipherSuite)
                result.putString("server_sha256", AtvTls.certificateSha256(AtvTls.peerCertificate(socket)))
            }
            result.putBoolean("connected", true)
            if (controlOnly || voiceStart) {
                stage = "control_handshake"
                val deviceId = requireNotNull(request.getString("deviceId"))
                val connection = requireNotNull(AtvConnectionStore(targetContext).get(deviceId))
                require(connection.host == host) { "The requested host differs from the paired TV." }
                AtvRemoteVoiceClient(connection, identity, onProtocolEvent = { event ->
                    if (event == "tx field=10 keycode=84 direction=3") result.putBoolean("search_sent", true)
                    synchronized(trace) {
                        if (trace.size < 100) trace.add("${android.os.SystemClock.elapsedRealtime() - started} ms $event")
                    }
                }).use { client ->
                    client.connect()
                    result.putBoolean("control_ready", true)
                    if (voiceStart) {
                        stage = "voice_begin"
                        val settleMillis = request.getString("settleMillis")?.toLongOrNull() ?: 0L
                        require(settleMillis in 0L..2_000L)
                        if (settleMillis > 0) Thread.sleep(settleMillis)
                        require(request.getString("voiceActivation") == null) { "Alternate diagnostic keys are no longer used." }
                        client.beginVoice()
                        result.putBoolean("voice_begin_accepted", true)
                        client.endVoice()
                    }
                }
            }
            if (displayCode) {
                stage = "pairing_start"
                AtvPairingSession(host, identity).use { it.start() }
                result.putBoolean("pairing_code_requested", true)
            }
            result.putString("protocol_trace", synchronized(trace) { trace.joinToString("\n") })
            result.putBoolean("diagnostic_succeeded", true)
            finish(Activity.RESULT_OK, result)
        } catch (error: Exception) {
            result.putBoolean("diagnostic_succeeded", false)
            result.putString("stage", stage)
            result.putString("protocol_trace", synchronized(trace) { trace.joinToString("\n") })
            // Only TLS/provider exceptions from this TLS-only operation; no user PIN/audio exists.
            val causes = generateSequence<Throwable>(error) { it.cause }.take(8)
                .joinToString("\n") { "${it.javaClass.name}: ${it.message.orEmpty().take(1200)}" }
            result.putString("error", causes)
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
