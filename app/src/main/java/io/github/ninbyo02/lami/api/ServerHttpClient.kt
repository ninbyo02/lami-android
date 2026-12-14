package io.github.ninbyo02.lami.api

import io.github.ninbyo02.lami.util.PUBLIC_CLEARTEXT_ERROR_MESSAGE
import io.github.ninbyo02.lami.util.isLocalServerAddress
import io.github.ninbyo02.lami.util.isLoopbackServerHost
import io.github.ninbyo02.lami.util.serverUrlPolicyError
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request

/** Model and bridge requests share the same policy for DNS, proxying and redirects. */
internal class ServerHttpClient(client: OkHttpClient) : Call.Factory {
    private val https = buildClient(client, cleartext = false)
    private val http = buildClient(client, cleartext = true)

    override fun newCall(request: Request): Call =
        (if (request.url.isHttps) https else http).newCall(request)

    private fun buildClient(client: OkHttpClient, cleartext: Boolean): OkHttpClient {
        val builder = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val request = chain.request()
                if (request.url.isHttps == cleartext) throw IOException(PUBLIC_CLEARTEXT_ERROR_MESSAGE)
                serverUrlPolicyError(request.url, request.hasCredentials())?.let { throw IOException(it) }
                chain.proceed(request)
            }
        if (cleartext) {
            builder.proxy(Proxy.NO_PROXY)
            builder.dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    requireLocalDnsAddresses(hostname, client.dns.lookup(hostname))
            })
            builder.addNetworkInterceptor { chain ->
                val request = chain.request()
                serverUrlPolicyError(request.url, request.hasCredentials())?.let { throw IOException(it) }
                val route = chain.connection()?.route()
                val address = route?.socketAddress?.address
                if (route?.proxy?.type() != Proxy.Type.DIRECT || address == null ||
                    !isPermittedHttpAddress(request.url.host, address)
                ) throw IOException(PUBLIC_CLEARTEXT_ERROR_MESSAGE)
                chain.proceed(request)
            }
        }
        return builder.build()
    }
}

internal fun serverHttpClient(connectTimeoutMs: Long, readTimeoutMs: Long): ServerHttpClient =
    ServerHttpClient(OkHttpClient.Builder()
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .build())

internal fun Request.Builder.bearerToken(key: String?): Request.Builder = apply {
    key?.takeIf(String::isNotBlank)?.let { header("Authorization", "Bearer $it") }
}

internal fun requireLocalDnsAddresses(host: String, addresses: List<InetAddress>): List<InetAddress> {
    if (addresses.isEmpty() || addresses.any { !isPermittedHttpAddress(host, it) }) {
        throw UnknownHostException(PUBLIC_CLEARTEXT_ERROR_MESSAGE)
    }
    return addresses
}

private fun isPermittedHttpAddress(host: String, address: InetAddress): Boolean =
    if (isLoopbackServerHost(host)) address.isLoopbackAddress else isLocalServerAddress(address)

private fun Request.hasCredentials(): Boolean =
    header("Authorization") != null || header("Proxy-Authorization") != null ||
        header("Cookie") != null || header("X-Api-Key") != null
