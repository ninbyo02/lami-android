package io.github.ninbyo02.lami.util

import io.github.ninbyo02.lami.api.ssh.isSshServerHost
import java.net.Inet4Address
import java.net.InetAddress
import java.text.Normalizer
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

const val PORT_ERROR_MESSAGE = "URLは https://host:port 形式で入力してください。半角数字でポートを入力してください"
const val PUBLIC_CLEARTEXT_ERROR_MESSAGE =
    "公開ネットワークへのHTTP接続は許可されません。HTTPSまたはローカルネットワークのアドレスを使用してください"
internal const val AUTHENTICATED_HTTPS_REQUIRED =
    "接続キーを使うにはHTTPSが必要です。端末内のループバック接続では明示的にHTTPを指定できます"

fun normalizeUrlInput(input: String): String =
    Normalizer.normalize(input.trim(), Normalizer.Form.NFKC)

private fun withDefaultScheme(input: String): String {
    if (input.isBlank() || "://" in input ||
        input.startsWith("http:", ignoreCase = true) || input.startsWith("https:", ignoreCase = true)
    ) return input
    return "https://$input"
}

internal fun parseServerUrl(rawUrl: String): HttpUrl? {
    val input = withDefaultScheme(normalizeUrlInput(rawUrl))
    if ('\\' in input || !input.contains("://")) return null
    val url = input.toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
        return null
    }
    return url
}

internal fun normalizeServerBaseUrl(rawUrl: String, authenticated: Boolean = false): String? {
    val url = parseServerUrl(rawUrl) ?: return null
    if (serverUrlPolicyError(url, authenticated) != null) return null
    return url.toString().trimEnd('/') + "/"
}

data class UrlValidationResult(
    val normalizedUrl: String,
    val isValid: Boolean,
    val errorMessage: String? = null,
)

fun validateUrlFormat(urlString: String, authenticated: Boolean = false): UrlValidationResult {
    val normalized = withDefaultScheme(normalizeUrlInput(urlString))
    val url = parseServerUrl(normalized)
    val error = if (url == null) PORT_ERROR_MESSAGE else serverUrlPolicyError(url, authenticated)
    return UrlValidationResult(normalized, error == null, error)
}

internal fun serverUrlPolicyError(url: HttpUrl, authenticated: Boolean): String? = when {
    url.username.isNotEmpty() || url.password.isNotEmpty() -> PORT_ERROR_MESSAGE
    isSshServerHost(url.host) -> if (url.isHttps) PORT_ERROR_MESSAGE else null
    url.isHttps -> null
    authenticated && !isLoopbackServerHost(url.host) -> AUTHENTICATED_HTTPS_REQUIRED
    !isLocalOrPrivateHost(url.host) -> PUBLIC_CLEARTEXT_ERROR_MESSAGE
    else -> null
}

internal fun isLoopbackServerHost(host: String): Boolean =
    host.equals("localhost", ignoreCase = true) || numericServerAddress(host)?.isLoopbackAddress == true

internal fun isLocalOrPrivateHost(rawHost: String): Boolean {
    val host = rawHost.trim().removeSurrounding("[", "]").trimEnd('.').lowercase(Locale.ROOT)
    if (host.isBlank()) return false
    numericServerAddress(host)?.let { return isLocalServerAddress(it) }
    return host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".lan") ||
        host.endsWith(".home.arpa") || (!host.contains('.') && !host.contains(':'))
}

internal fun isLocalServerAddress(address: InetAddress): Boolean {
    if (address.isLoopbackAddress || address.isLinkLocalAddress) return true
    val bytes = address.address
    return if (address is Inet4Address) {
        address.isSiteLocalAddress || (bytes[0].toInt() == 100 && (bytes[1].toInt() and 0xff) in 64..127)
    } else {
        (bytes[0].toInt() and 0xfe) == 0xfc
    }
}

private fun numericServerAddress(host: String): InetAddress? {
    // The IPv6 branch handles address literals only. Hostnames are resolved by the HTTP client.
    if (':' in host) return runCatching { InetAddress.getByName(host) }.getOrNull()
    val parts = host.split('.')
    if (parts.size != 4) return null
    val bytes = ByteArray(4)
    for ((index, part) in parts.withIndex()) {
        val value = part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        bytes[index] = value.toByte()
    }
    return InetAddress.getByAddress(bytes)
}
