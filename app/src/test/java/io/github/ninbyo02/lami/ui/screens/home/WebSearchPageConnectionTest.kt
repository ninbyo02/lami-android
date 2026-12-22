package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.api.createLocalTlsFixture
import io.github.ninbyo02.lami.skills.web.WebResearchRead
import io.github.ninbyo02.lami.skills.web.WebResearchReadFailure
import io.github.ninbyo02.lami.skills.web.WebSearchBodyStatus
import io.github.ninbyo02.lami.skills.web.WebSearchHit
import io.github.ninbyo02.lami.skills.web.WebSearchPageClient
import io.github.ninbyo02.lami.viewmodels.LocalStreamingChatServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
class WebSearchPageConnectionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val loopback = InetAddress.getByName("127.0.0.1")
    private val publicAddress = InetAddress.getByName("8.8.8.8")
    private val privateAddress = InetAddress.getByName("192.168.1.10")
    private val firstHost = "first.example.org"
    private val secondHost = "second.example.org"
    private val thirdHost = "third.example.org"
    private val blockedHost = "blocked.example.org"
    private val text = "This HTTPS page contains enough public research text to be accepted by the page reader."
    private val tls by lazy {
        createLocalTlsFixture(temporaryFolder.newFolder(), "DNS:$firstHost,DNS:$secondHost,DNS:$thirdHost")
    }

    @Test
    fun systemProxiesCannotBypassPrivateDnsForAnyReader() = runBlocking {
        underSystemProxySettings {
            val connection = ConnectionFixture(mapOf(blockedHost to listOf(privateAddress)))
            val url = "https://$blockedHost/"

            assertEquals(
                WebResearchRead.Unavailable(WebResearchReadFailure.NETWORK), connection.reader.readOriginal(url),
            )
            val hit = WebSearchHit("Fixture", url, "Snippet")
            assertEquals(WebSearchBodyStatus.UNAVAILABLE, connection.reader.read(hit, "research").bodyStatus)
            assertNull(connection.reader.readResearchIndex(url.toHttpUrl()))

            assertEquals(listOf(blockedHost, blockedHost, blockedHost), connection.lookups)
            assertTrue(connection.routes.isEmpty())
        }
    }

    @Test
    fun unavailableDirectConnectionDoesNotFallBackToProxy() = runBlocking {
        underSystemProxySettings {
            val url = "https://$firstHost/"
            val connection = ConnectionFixture(mapOf(firstHost to listOf(publicAddress)))

            assertEquals(
                WebResearchRead.Unavailable(WebResearchReadFailure.NETWORK), connection.reader.readOriginal(url),
            )
            assertEquals(listOf(firstHost), connection.lookups)
            connection.assertDirectRoutes(url)
        }
    }

    @Test
    fun publicRedirectChainUsesDirectConnectionsAndResolvesEveryHost() = runBlocking {
        underSystemProxySettings {
            server(200).use { third ->
                val thirdUrl = third.httpsUrl(thirdHost)
                server(307, thirdUrl).use { second ->
                    val secondUrl = second.httpsUrl(secondHost)
                    server(302, secondUrl).use { first ->
                        val firstUrl = first.httpsUrl(firstHost)
                        val connection = ConnectionFixture(
                            listOf(firstHost, secondHost, thirdHost).associateWith { listOf(publicAddress) },
                            firstUrl, secondUrl, thirdUrl,
                        )

                        val result = connection.reader.readOriginal(firstUrl) as WebResearchRead.Read
                        assertEquals(thirdUrl, result.original.url)
                        assertTrue(result.original.lines.any { text in it })
                        assertEquals(listOf(firstHost, secondHost, thirdHost), connection.lookups)
                        connection.assertDirectRoutes(firstUrl, secondUrl, thirdUrl)
                    }
                }
            }
        }
    }

    @Test
    fun secondRedirectWithMixedPublicAndPrivateDnsIsRejectedBeforeConnecting() = runBlocking {
        underSystemProxySettings {
            server(308, "https://$blockedHost/").use { second ->
                val secondUrl = second.httpsUrl(secondHost)
                server(301, secondUrl).use { first ->
                    val firstUrl = first.httpsUrl(firstHost)
                    val connection = ConnectionFixture(
                        mapOf(
                            firstHost to listOf(publicAddress),
                            secondHost to listOf(publicAddress),
                            blockedHost to listOf(publicAddress, privateAddress),
                        ),
                        firstUrl, secondUrl,
                    )

                    assertEquals(
                        WebResearchRead.Unavailable(WebResearchReadFailure.NETWORK),
                        connection.reader.readOriginal(firstUrl),
                    )
                    assertEquals(listOf(firstHost, secondHost, blockedHost), connection.lookups)
                    connection.assertDirectRoutes(firstUrl, secondUrl)
                }
            }
        }
    }

    @Test
    fun forbiddenRedirectUrlsAreRejectedBeforeDns() = runBlocking {
        underSystemProxySettings {
            val redirects = listOf(
                301 to "https://127.0.0.1/",
                302 to "http://$secondHost/",
                303 to "https://router.local/",
                307 to "https://name:secret@$secondHost/",
                308 to "//192.168.1.10/",
            )
            for ((status, location) in redirects) {
                server(status, location).use { first ->
                    val firstUrl = first.httpsUrl(firstHost)
                    val connection = ConnectionFixture(mapOf(firstHost to listOf(publicAddress)), firstUrl)

                    assertEquals(
                        location,
                        WebResearchRead.Unavailable(WebResearchReadFailure.INVALID_URL),
                        connection.reader.readOriginal(firstUrl),
                    )
                    assertEquals(listOf(firstHost), connection.lookups)
                    connection.assertDirectRoutes(firstUrl)
                }
            }
        }
    }

    @Test
    fun researchIndexDoesNotFollowRedirects() = runBlocking {
        underSystemProxySettings {
            server(302, "https://$blockedHost/").use { first ->
                val firstUrl = first.httpsUrl(firstHost)
                val connection = ConnectionFixture(mapOf(firstHost to listOf(publicAddress)), firstUrl)

                assertNull(connection.reader.readResearchIndex(firstUrl.toHttpUrl()))
                assertEquals(listOf(firstHost), connection.lookups)
                connection.assertDirectRoutes(firstUrl)
            }
        }
    }

    private suspend fun underSystemProxySettings(verify: suspend () -> Unit) {
        // An unused loopback listener makes both proxy settings safe even if the policy regresses.
        ServerSocket(0, 8, loopback).use { listener ->
            val address = InetSocketAddress(loopback, listener.localPort)
            val previous = ProxySelector.getDefault()
            try {
                for (proxy in listOf(Proxy(Proxy.Type.HTTP, address), Proxy(Proxy.Type.SOCKS, address), Proxy.NO_PROXY)) {
                    val selections = CopyOnWriteArrayList<URI>()
                    ProxySelector.setDefault(object : ProxySelector() {
                        override fun select(uri: URI): List<Proxy> {
                            selections += uri
                            return listOf(proxy)
                        }

                        override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) = Unit
                    })
                    verify()
                    assertTrue("Unexpected proxy selection for $proxy: $selections", selections.isEmpty())
                }
            } finally {
                ProxySelector.setDefault(previous)
            }
        }
    }

    private fun server(status: Int, location: String? = null) = LocalStreamingChatServer(
        listener = tls.context.serverSocketFactory.createServerSocket(0, 8, loopback),
        management = { _, _, _ -> status to JSONObject().put("document", text) },
        responseHeaders = location?.let { mapOf("Location" to it) }.orEmpty(),
        responseContentType = "text/plain",
    )

    private fun LocalStreamingChatServer.httpsUrl(host: String): String =
        url.toHttpUrl().newBuilder().scheme("https").host(host).build().toString()

    private inner class ConnectionFixture(answers: Map<String, List<InetAddress>>, vararg urls: String) {
        val lookups = CopyOnWriteArrayList<String>()
        val routes = CopyOnWriteArrayList<Pair<InetSocketAddress, Proxy>>()
        private val ports = urls.map { it.toHttpUrl().port }.toSet()

        val reader = WebSearchPageClient(
            dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    lookups += hostname
                    return answers[hostname] ?: throw UnknownHostException("Unexpected DNS lookup: $hostname")
                }
            },
            builder = OkHttpClient.Builder()
                .sslSocketFactory(tls.context.socketFactory, tls.trustManager)
                .socketFactory(object : SocketFactory() {
                    // Map only the fixture's public IP and ports to the loopback TLS servers.
                    // The resolved destination and selected proxy are recorded before connecting.
                    override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
                        override fun connect(endpoint: SocketAddress, timeout: Int) {
                            val target = endpoint as InetSocketAddress
                            if (target.address != publicAddress || target.port !in ports) {
                                throw IOException("Unexpected fixture destination: $target")
                            }
                            super.connect(InetSocketAddress(loopback, target.port), timeout)
                        }
                    }

                    override fun createSocket(host: String, port: Int): Socket = error("Expected unconnected socket")
                    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
                        error("Expected unconnected socket")
                    override fun createSocket(host: InetAddress, port: Int): Socket = error("Expected unconnected socket")
                    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
                        error("Expected unconnected socket")
                })
                .eventListener(object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        routes += inetSocketAddress to proxy
                    }
                }),
        )

        fun assertDirectRoutes(vararg urls: String) {
            assertEquals(urls.map { InetSocketAddress(publicAddress, it.toHttpUrl().port) to Proxy.NO_PROXY }, routes)
        }
    }
}
