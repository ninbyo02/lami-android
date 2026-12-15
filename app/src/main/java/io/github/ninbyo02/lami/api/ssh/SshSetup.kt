package io.github.ninbyo02.lami.api.ssh

import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import java.security.MessageDigest
import java.util.Base64
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal const val SSH_HOST_KEY_ALGORITHM = "ecdsa-sha2-nistp256"
private val sshServerHostPattern = Regex("[a-f0-9]{40}\\.lami-ssh\\.invalid")

internal fun isSshServerHost(host: String): Boolean = sshServerHostPattern.matches(host)

internal class SshPc(val address: String, val port: Int, val hostKey: ByteArray) {
    private val digest = MessageDigest.getInstance("SHA-256").digest(hostKey)
    val host = digest.copyOf(20).joinToString("") { "%02x".format(it) } + ".lami-ssh.invalid"

    fun url(port: Int, path: String): HttpUrl = HttpUrl.Builder().scheme("http")
        .host(host).port(port).encodedPath(path).build()
}

internal class SshPairing(val name: String, val pc: SshPc, val code: String)

internal fun parseSshPairing(text: String): SshPairing? = runCatching {
    require(text.length <= 2048)
    val qr = JSONObject(text)
    require(qr.getString("type") == "lami-ssh-pc-setup" && qr.opt("version") == 1)
    val address = HttpUrl.Builder().scheme("https")
        .host(qr.getString("host").trim().removeSurrounding("[", "]")).build().host
    require(!isSshServerHost(address))
    val port = qr.getInt("port")
    require(port in 1..65535)
    val key = qr.getString("host_key").trim().split(Regex("\\s+"))
    require(key.size >= 2 && key[0] == SSH_HOST_KEY_ALGORITHM)
    val blob = Base64.getDecoder().decode(key[1])
    require(blob.size == 104 && blob.copyOfRange(4, 23).decodeToString() == SSH_HOST_KEY_ALGORITHM)
    val code = qr.getString("code")
    require(code.matches(Regex("[A-Za-z0-9_-]{32}")))
    SshPairing(qr.optString("name").take(100).ifBlank { address }, SshPc(address, port, blob), code)
}.getOrNull()

internal class SshEndpoint(
    val provider: RemoteProvider,
    val url: HttpUrl,
    val apiKey: String,
    val codexUrl: String?,
)

internal class SshServices(val bridge: SshEndpoint, val inference: List<SshEndpoint>)

internal fun parseSshServices(pc: SshPc, json: JSONObject): SshServices {
    require(json.opt("version") == 1)
    val bridge = readEndpoint(pc, json.getJSONObject("bridge"), RemoteProvider.CODEX)
    require(bridge.url.encodedPath == "/v1" && bridge.apiKey.length >= 32)
    val entries = json.getJSONArray("services")
    require(entries.length() in 1..16)
    val endpoints = List(entries.length()) { index ->
        val entry = entries.getJSONObject(index)
        val provider = RemoteProvider.entries.single { it.storageValue == entry.getString("provider") }
        require(provider != RemoteProvider.CODEX)
        readEndpoint(pc, entry, provider)
    }
    require(endpoints.map { it.url }.distinct().size == endpoints.size && endpoints.none { it.url == bridge.url })
    return SshServices(bridge, endpoints)
}

private fun readEndpoint(pc: SshPc, json: JSONObject, provider: RemoteProvider): SshEndpoint {
    val port = json.getInt("port")
    require(port in 1..65535)
    val path = json.getString("path").trimEnd('/').ifEmpty { "/" }
    require(path.startsWith('/') && path.none { it in "?#\\" || it.isISOControl() })
    val apiKey = json.getString("key")
    require(apiKey.length <= 4096 && apiKey.all { it in '!'..'~' })
    val alias = json.optString("codex_url").takeIf(String::isNotEmpty)?.let { raw ->
        requireNotNull(raw.toHttpUrlOrNull()).also { url ->
            require(url.username.isEmpty() && url.password.isEmpty() &&
                url.query == null && url.fragment == null && !isSshServerHost(url.host))
        }.toString().trimEnd('/')
    }
    return SshEndpoint(provider, pc.url(port, path), apiKey, alias)
}
