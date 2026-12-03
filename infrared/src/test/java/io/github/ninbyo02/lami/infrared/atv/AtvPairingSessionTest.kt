package io.github.ninbyo02.lami.infrared.atv

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.EOFException
import java.io.SequenceInputStream
import java.lang.reflect.Proxy
import java.math.BigInteger
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import org.junit.Assert.*
import org.junit.Test

class AtvPairingSessionTest {
    private val client = certificate("client")
    private val server = certificate("server")
    private val identity = AtvClientIdentity(object : PrivateKey {
        override fun getAlgorithm() = "RSA"
        override fun getFormat() = "test-only"
        override fun getEncoded() = byteArrayOf(1)
    }, client)

    @Test
    fun independentlyComputedFixtureUsesUnsignedRsaIntegersAndChecksTheDisplayedCode() {
        // Public certificates were generated solely for tests; Python cryptography independently
        // computed SHA256(n_client || e_client || n_tv || e_tv || 0x1234).
        val expected = "32d4d5c38eb1fa3d83d7e042d452142b01eaa5f3874c9d0bc62e781ca8b70ea0"
        assertEquals(expected, hex(AtvPairingSecret.derive(client, server, "321234")))
        assertEquals(expected, hex(AtvPairingSecret.derive(client, server, "  321234  ")))
        assertArrayEquals(byteArrayOf(0x80.toByte()), AtvPairingSecret.unsigned(BigInteger("80", 16)))
        assertArrayEquals(byteArrayOf(1, 0, 1), AtvPairingSecret.unsigned(BigInteger("10001", 16)))
        for (bad in listOf("001234", "32123", "3212340", "32 1234", "32GGGG", "３２１２３４")) {
            val error = assertThrows(AtvPairingCodeException::class.java) { AtvPairingSecret.derive(client, server, bad) }
            assertFalse(error.message.orEmpty().contains(bad))
        }
        assertThrows(AtvPairingCodeException::class.java) { AtvPairingSecret.derive(server, client, "321234") }
    }

    @Test
    fun fullExchangeKeepsThePairingSocketAndReturnsOnlyTheValidatedTvIdentity() {
        val fake = FakeSocket(handshake() + response(41), server)
        val session = session(fake)
        session.start()
        assertEquals("Test TV", session.tvName)
        assertFalse(fake.closedFlag)
        val sentBeforeCode = messages(fake)
        assertEquals(3, sentBeforeCode.size)
        assertEquals("atvremote", sentBeforeCode[0].message(10)?.text(1))
        assertEquals("LAMI unit", sentBeforeCode[0].message(10)?.text(2))
        assertEquals(1, sentBeforeCode[1].message(20)?.int(3))
        assertEquals(3, sentBeforeCode[1].message(20)?.messages(1)?.single()?.int(1))
        assertEquals(6, sentBeforeCode[2].message(30)?.message(1)?.int(2))
        val result = session.finish("321234")
        assertEquals(AtvConnection("tv.example", AtvTls.certificateSha256(server)), result)
        assertTrue(fake.closedFlag)
        val sent = messages(fake)
        assertEquals(4, sent.size)
        assertArrayEquals(AtvPairingSecret.derive(client, server, "321234"), sent.last().message(40)?.bytes(1))
        assertThrows(IOException::class.java) { session.finish("321234") }
        session.close()
    }

    @Test
    fun aLocallyMistypedCodeDoesNotContactTheTvOrConsumeAnAttempt() {
        val fake = FakeSocket(handshake() + response(41), server)
        val session = session(fake)
        session.start()
        val before = fake.written.toByteArray()
        assertThrows(AtvPairingCodeException::class.java) { session.finish("001234") }
        assertArrayEquals(before, fake.written.toByteArray())
        assertFalse(fake.closedFlag)
        assertEquals("tv.example", session.finish("321234").host)
    }

    @Test
    fun anOptionalSecretEchoMustMatchAndAospCompatibleEmptyEchoIsAccepted() {
        val secret = AtvPairingSecret.derive(client, server, "321234")
        for (echo in listOf(null, byteArrayOf(), secret)) {
            val ack = if (echo == null) response(41) else response(41, AtvWire.bytes(1, echo))
            val fake = FakeSocket(handshake() + ack, server)
            session(fake).use { it.start(); assertEquals("tv.example", it.finish("321234").host) }
        }
        val fake = FakeSocket(handshake() + response(41, AtvWire.bytes(1, ByteArray(32) { 7 })), server)
        session(fake).use {
            it.start()
            assertThrows(IOException::class.java) { it.finish("321234") }
            assertTrue(fake.closedFlag)
        }
    }

    @Test
    fun rejectsMalformedOrderErrorsUnsupportedEncodingAndMissingAcknowledgments() {
        val incompatible = AtvWire.nested(2, AtvWire.int(1, 2), AtvWire.int(2, 6))
        val starts = listOf(
            response(31),
            framed(AtvWire.int(1, 2), AtvWire.int(2, 402), AtvWire.nested(11)),
            framed(AtvWire.int(1, 1), AtvWire.int(2, 200), AtvWire.nested(11)),
            framed(AtvWire.int(1, 2), AtvWire.int(2, 200), AtvWire.nested(11), AtvWire.nested(20)),
            response(11) + response(20, incompatible),
        )
        starts.forEach { bytes ->
            val fake = FakeSocket(bytes, server)
            assertThrows(IOException::class.java) { session(fake).start() }
            assertTrue(fake.closedFlag)
        }
        val fake = FakeSocket(handshake() + response(31), server)
        session(fake).use {
            it.start()
            assertThrows(IOException::class.java) { it.finish("321234") }
            assertTrue(fake.closedFlag)
        }
    }

    @Test
    fun closeCancelsAnInFlightReadAndNeverSendsAfterCancellation() {
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val input = object : InputStream() {
            override fun read(): Int {
                entered.countDown()
                closed.await()
                throw IOException("closed")
            }
        }
        val fake = FakeSocket(input, server, onClose = { closed.countDown() })
        val session = session(fake)
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val thread = Thread {
            try { session.start() } catch (error: Throwable) { failure.set(error) } finally { done.countDown() }
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            session.close()
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertTrue(failure.get() is IOException)
            assertTrue(fake.closedFlag)
            assertEquals(1, messages(fake).size)
            assertThrows(IOException::class.java) { session.finish("321234") }
        } finally { session.close(); thread.interrupt() }
    }

    @Test
    fun aCancellationBetweenSocketCreationAndFirstRequestNeverSendsAFrame() {
        val fake = FakeSocket(handshake(), server)
        lateinit var pairing: AtvPairingSession
        pairing = AtvPairingSession("tv.example", identity, "LAMI") { created ->
            created(fake); pairing.close(); fake
        }
        assertThrows(IOException::class.java) { pairing.start() }
        assertTrue(fake.closedFlag)
        assertEquals(0, fake.written.size())
    }

    @Test
    fun tlsConnectionFailuresAreClassifiedWithoutExposingProviderTextAndKeepTheirCauses() {
        val cases = listOf(
            SSLHandshakeException("provider secret TV 321234") to "TLS認証",
            ConnectException("refused TV 321234") to "接続が受け付けられません",
            SocketTimeoutException("timeout TV 321234") to "タイムアウト",
            EOFException("remote TV 321234") to "接続が切れました",
            IOException("TV untrusted payload 321234") to "通信に失敗",
        )
        for ((original, classification) in cases) {
            val pairing = AtvPairingSession("tv.example", identity, "LAMI") { throw original }
            val error = assertThrows(IOException::class.java) { pairing.start() }
            assertTrue(error.message.orEmpty().startsWith("TLS/TV接続："))
            assertTrue(error.message.orEmpty().contains(classification))
            assertFalse(error.message.orEmpty().contains("321234"))
            assertFalse(error.message.orEmpty().contains(original.message.orEmpty()))
            assertSame(original, error.cause)
        }
    }

    @Test
    fun eachExchangeIdentifiesItsPhaseAndKeepsRawFailuresOnlyAsCauses() {
        val stages = listOf(
            byteArrayOf() to "開始要求",
            response(11) to "コード形式確認",
            (response(11) + response(20)) to "コード表示要求",
            handshake() to "コード確認",
        )
        for ((prefix, phase) in stages) {
            val original = IOException("TV remote/user data 321234")
            val incoming = SequenceInputStream(ByteArrayInputStream(prefix), object : InputStream() {
                override fun read(): Int = throw original
            })
            val fake = FakeSocket(incoming, server)
            session(fake).use { pairing ->
                val error = assertThrows(IOException::class.java) {
                    pairing.start()
                    if (phase == "コード確認") pairing.finish("321234")
                }
                assertTrue(error.message.orEmpty().startsWith("$phase："))
                assertFalse(error.message.orEmpty().contains("321234"))
                assertFalse(error.message.orEmpty().contains("remote/user"))
                assertSame(original, error.cause)
                assertTrue(fake.closedFlag)
            }
        }
    }

    @Test
    fun nestedTimeoutsAndCleanEofRetainTheCorrectExchangePhase() {
        val timeout = SocketTimeoutException("private TV 321234")
        val wrapped = IOException("frame error TV 321234", timeout)
        val incoming = SequenceInputStream(ByteArrayInputStream(response(11)), object : InputStream() {
            override fun read(): Int = throw wrapped
        })
        val fake = FakeSocket(incoming, server)
        val timedOut = assertThrows(IOException::class.java) { session(fake).start() }
        assertTrue(timedOut.message.orEmpty().startsWith("コード形式確認："))
        assertTrue(timedOut.message.orEmpty().contains("タイムアウト"))
        assertFalse(timedOut.message.orEmpty().contains("321234"))
        assertSame(wrapped, timedOut.cause)
        assertSame(timeout, timedOut.cause?.cause)

        val ended = FakeSocket(response(11) + response(20), server)
        val eof = assertThrows(IOException::class.java) { session(ended).start() }
        assertTrue(eof.message.orEmpty().startsWith("コード表示要求："))
        assertTrue(eof.message.orEmpty().contains("接続が切れました"))
        assertTrue(eof.cause is EOFException)
    }

    @Test
    fun clientKeyManagerOffersOnlyTheInstallationRsaCertificateAndPinsEveryControlPeer() {
        val keys = AtvClientKeyManager(identity)
        val alias = keys.chooseClientAlias(arrayOf("EC", "RSA"), emptyArray(), null)
        assertNotNull(alias)
        assertSame(identity.privateKey, keys.getPrivateKey(alias))
        assertArrayEquals(arrayOf(client), keys.getCertificateChain(alias))
        assertNull(keys.chooseClientAlias(arrayOf("EC"), null, null))
        assertNull(keys.getPrivateKey("unknown"))
        assertNull(keys.getCertificateChain("unknown"))
        assertNull(keys.chooseServerAlias("RSA", null, null))
        AtvServerTrustManager(null).checkServerTrusted(arrayOf(server), "RSA")
        val trust = AtvServerTrustManager(AtvTls.certificateSha256(server))
        trust.checkServerTrusted(arrayOf(server), "RSA")
        assertThrows(java.security.cert.CertificateException::class.java) { trust.checkServerTrusted(arrayOf(client), "RSA") }
        assertThrows(java.security.cert.CertificateException::class.java) { trust.checkServerTrusted(emptyArray(), "RSA") }
        assertThrows(IllegalArgumentException::class.java) { AtvServerTrustManager("not-a-pin") }
    }

    private fun session(fake: FakeSocket) = AtvPairingSession("TV.EXAMPLE", identity, "LAMI unit") { created ->
        created(fake); fake
    }
    private fun handshake() = response(11, AtvWire.text(1, "Test TV")) +
        response(20, AtvWire.nested(2, AtvWire.int(1, 3), AtvWire.int(2, 6))) + response(31)
    private fun response(field: Int, vararg body: AtvWire.Field) = framed(AtvWire.int(1, 2), AtvWire.int(2, 200),
        AtvWire.bytes(field, AtvWire.encode(*body)))
    private fun framed(vararg fields: AtvWire.Field) = ByteArrayOutputStream().apply {
        AtvFrames.write(this, AtvWire.encode(*fields))
    }.toByteArray()
    private fun messages(fake: FakeSocket): List<AtvWireMessage> {
        val input = ByteArrayInputStream(fake.written.toByteArray())
        return buildList { while (true) add(AtvWire.parse(AtvFrames.read(input) ?: break)) }
    }
    private fun certificate(name: String) = javaClass.getResourceAsStream("/atv/$name.pem")!!.use {
        CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
    }
    private fun hex(value: ByteArray) = value.joinToString("") { "%02x".format(it.toInt() and 255) }

    private class FakeSocket(
        private val incoming: InputStream,
        private val peer: X509Certificate,
        private val onClose: () -> Unit = {},
    ) : SSLSocket() {
        constructor(bytes: ByteArray, peer: X509Certificate) : this(ByteArrayInputStream(bytes), peer)
        val written = ByteArrayOutputStream()
        @Volatile var closedFlag = false
        override fun getInputStream() = incoming
        override fun getOutputStream() = written
        override fun close() { closedFlag = true; onClose() }
        override fun getSession() = Proxy.newProxyInstance(SSLSession::class.java.classLoader, arrayOf(SSLSession::class.java)) { _, method, _ ->
            when (method.name) { "getPeerCertificates" -> arrayOf(peer); else -> null }
        } as SSLSession
        override fun getSupportedCipherSuites() = emptyArray<String>()
        override fun getEnabledCipherSuites() = emptyArray<String>()
        override fun setEnabledCipherSuites(suites: Array<out String>?) = Unit
        override fun getSupportedProtocols() = arrayOf("TLSv1.2")
        override fun getEnabledProtocols() = arrayOf("TLSv1.2")
        override fun setEnabledProtocols(protocols: Array<out String>?) = Unit
        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun startHandshake() = Unit
        override fun setUseClientMode(mode: Boolean) = Unit
        override fun getUseClientMode() = true
        override fun setNeedClientAuth(need: Boolean) = Unit
        override fun getNeedClientAuth() = false
        override fun setWantClientAuth(want: Boolean) = Unit
        override fun getWantClientAuth() = false
        override fun setEnableSessionCreation(flag: Boolean) = Unit
        override fun getEnableSessionCreation() = true
    }
}
