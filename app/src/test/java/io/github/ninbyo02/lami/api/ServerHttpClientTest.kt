package io.github.ninbyo02.lami.api

import io.github.ninbyo02.lami.util.AUTHENTICATED_HTTPS_REQUIRED
import io.github.ninbyo02.lami.viewmodels.LocalStreamingChatServer
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class ServerHttpClientTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test
    fun `cleartext resolution accepts only local addresses and loopback names stay on loopback`() {
        val local = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 4, 8))
        val outside = InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 12))

        assertEquals(listOf(local), requireLocalDnsAddresses("pc.local", listOf(local)))
        assertEquals(listOf(loopback), requireLocalDnsAddresses("localhost", listOf(loopback)))
        assertThrows(UnknownHostException::class.java) { requireLocalDnsAddresses("pc.local", listOf(outside)) }
        assertThrows(UnknownHostException::class.java) { requireLocalDnsAddresses("pc.local", listOf(local, outside)) }
        assertThrows(UnknownHostException::class.java) { requireLocalDnsAddresses("localhost", listOf(local)) }
    }

    @Test
    fun `HTTP calls reject public DNS answers before attempting to connect`() {
        val outside = InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 12))
        val lookups = AtomicInteger()
        val client = ServerHttpClient(OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    assertEquals("pc.local", hostname)
                    lookups.incrementAndGet()
                    return listOf(outside)
                }
            })
            .eventListener(object : EventListener() {
                override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                    error("The transport must reject this DNS result before opening a socket")
                }
            }).build())
        val request = Request.Builder().url("http://pc.local:11434/").build()

        assertThrows(UnknownHostException::class.java) {
            client.newCall(request).execute().close()
        }
        assertEquals(1, lookups.get())
    }

    @Test
    fun `authenticated HTTP is rejected before DNS for a non-loopback host`() {
        val lookups = AtomicInteger()
        val client = ServerHttpClient(OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                lookups.incrementAndGet()
                throw UnknownHostException("Fixture must not be resolved")
            }
        }).build())
        val request = Request.Builder().url("http://pc.local:11434/").bearerToken("fixture-only").build()

        val failure = assertThrows(IOException::class.java) {
            client.newCall(request).execute().close()
        }

        assertEquals(AUTHENTICATED_HTTPS_REQUIRED, failure.message)
        assertEquals(0, lookups.get())
    }

    @Test
    fun `explicit loopback HTTP connects directly even with a proxy selector configured`() {
        val headers = AtomicReference<String>()
        val proxySelections = AtomicInteger()
        val selector = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> {
                proxySelections.incrementAndGet()
                return listOf(Proxy.NO_PROXY)
            }

            override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) = Unit
        }
        LocalStreamingChatServer(management = { _, requestHeaders, _ ->
            headers.set(requestHeaders)
            200 to JSONObject()
        }).use { local ->
            val client = ServerHttpClient(OkHttpClient.Builder().proxySelector(selector).build())
            val request = Request.Builder().url(local.url)
                .bearerToken("loopback-fixture").build()
            client.newCall(request).execute().use { assertEquals(200, it.code) }
        }
        assertTrue(headers.get().contains("Authorization: Bearer loopback-fixture", ignoreCase = true))
        assertEquals(0, proxySelections.get())
    }

    @Test
    fun `HTTP redirects are returned to the caller without contacting a second endpoint`() {
        val targetRequests = AtomicInteger()
        LocalStreamingChatServer(management = { _, _, _ ->
            targetRequests.incrementAndGet()
            200 to JSONObject()
        }).use { target ->
            LocalStreamingChatServer(
                management = { _, _, _ -> 307 to JSONObject() },
                responseHeaders = mapOf("Location" to target.url),
            ).use { initial ->
                val client = serverHttpClient(connectTimeoutMs = 2_000, readTimeoutMs = 2_000)
                val request = Request.Builder().url(initial.url).build()
                client.newCall(request).execute().use { assertEquals(307, it.code) }
            }
        }
        assertEquals(0, targetRequests.get())
    }

    @Test
    fun `authenticated HTTPS verifies TLS and delivers the credential to the trusted server`() {
        val fixture = temporaryTlsFixture()
        val received = AtomicReference<String>()
        val listener = fixture.context.serverSocketFactory.createServerSocket(0, 8, loopback)
        LocalStreamingChatServer(
            listener = listener,
            management = { _, requestHeaders, _ ->
                received.set(requestHeaders)
                200 to JSONObject()
            },
        ).use { server ->
            val request = Request.Builder().url(server.url.replaceFirst("http://", "https://"))
                .bearerToken("https-fixture").build()
            val defaultClient = serverHttpClient(connectTimeoutMs = 3_000, readTimeoutMs = 3_000)
            assertThrows(SSLHandshakeException::class.java) {
                defaultClient.newCall(request).execute().close()
            }
            val trustedClient = ServerHttpClient(OkHttpClient.Builder()
                .sslSocketFactory(fixture.context.socketFactory, fixture.trustManager)
                .build())
            trustedClient.newCall(request).execute().use { response ->
                assertEquals(200, response.code)
                assertTrue(response.handshake != null)
            }
            assertTrue(received.get().contains("Authorization: Bearer https-fixture", ignoreCase = true))
        }
    }

    private data class TlsFixture(val context: SSLContext, val trustManager: X509TrustManager)

    private fun temporaryTlsFixture(): TlsFixture {
        val password = "local-fixture"
        val keyStoreFile = File(temporaryFolder.newFolder(), "server.p12")
        val executableName = if (File.separatorChar == '\\') "keytool.exe" else "keytool"
        val keytool = File(System.getProperty("java.home"), "bin/$executableName")
        val process = ProcessBuilder(
            keytool.path, "-genkeypair", "-alias", "loopback", "-keyalg", "RSA", "-keysize", "2048",
            "-dname", "CN=localhost", "-ext", "SAN=IP:127.0.0.1", "-validity", "2", "-storetype", "PKCS12",
            "-keystore", keyStoreFile.path, "-storepass", password, "-noprompt",
        ).redirectErrorStream(true).start()
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Generating the temporary TLS fixture timed out")
        }
        check(process.exitValue() == 0) { process.inputStream.bufferedReader().use { it.readText() } }
        val store = KeyStore.getInstance("PKCS12").apply {
            keyStoreFile.inputStream().use { load(it, password.toCharArray()) }
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm(), "SunJSSE").apply {
            init(store, password.toCharArray())
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm(), "SunJSSE").apply { init(store) }
        val trustManager = trust.trustManagers.filterIsInstance<X509TrustManager>().single()
        val context = SSLContext.getInstance("TLS", "SunJSSE").apply { init(keys.keyManagers, arrayOf(trustManager), null) }
        return TlsFixture(context, trustManager)
    }

}
