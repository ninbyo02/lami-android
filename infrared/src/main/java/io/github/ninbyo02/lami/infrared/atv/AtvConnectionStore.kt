package io.github.ninbyo02.lami.infrared.atv

import android.content.Context
import android.content.SharedPreferences
import java.io.IOException
import java.net.IDN
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONObject
import org.json.JSONTokener

/** This connection uses TV-displayed PIN pairing, independently of Sony REST pre-shared keys. */
data class AtvConnection(val host: String, val serverCertificateSha256: String) {
    init {
        normalizeAtvHost(host)
        require(serverCertificateSha256.matches(Regex("[0-9a-f]{64}"))) {
            "TVの認証情報が不正です。もう一度ペアリングしてください。"
        }
    }
}

/** Only an address is accepted here; fixed protocol ports are owned by the client. No URL secrets. */
fun normalizeAtvHost(input: String): String {
    val address = input.trim()
    require(address.isNotEmpty() && address.length <= 253 && address.none {
        it.isWhitespace() || it.isISOControl() || it in "/?#@\\"
    } && !address.contains("://")) { "TVのIPアドレスまたはホスト名だけを入力してください。" }
    if (address.contains(':')) {
        val literal = if (address.startsWith('[') && address.endsWith(']')) address.substring(1, address.length - 1) else address
        require(literal.count { it == ':' } >= 2 && !literal.contains('%')) {
            "TVのアドレスにポート番号やURLは指定できません。"
        }
        val uri = try { URI("atv://[$literal]") } catch (_: Exception) { null }
        require(uri?.host != null && uri.port == -1 && uri.rawUserInfo == null) { "TVのIPアドレスの形式が不正です。" }
        return literal.lowercase(Locale.ROOT)
    }
    val host = try { IDN.toASCII(address.removeSuffix("."), IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT) }
        catch (_: Exception) { throw IllegalArgumentException("TVのホスト名の形式が不正です。") }
    require(host.isNotEmpty() && host.split('.').all { it.isNotEmpty() && it.length <= 63 }) {
        "TVのホスト名の形式が不正です。"
    }
    if (host.all { it.isDigit() || it == '.' } && host.contains('.')) {
        val octets = host.split('.')
        require(octets.size == 4 && octets.all { it.toIntOrNull()?.let { octet -> octet in 0..255 } == true }) {
            "TVのIPv4アドレスの形式が不正です。"
        }
    }
    return host
}

/** Private device-specific host/pin metadata; never included in infrared import/export. */
class AtvConnectionStore internal constructor(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE))

    fun get(deviceId: String): AtvConnection? = synchronized(preferences) {
        try {
            val raw = preferences.getString(preferenceKey(deviceId), null) ?: return@synchronized null
            require(raw.toByteArray(Charsets.UTF_8).size <= 2048)
            val tokenizer = JSONTokener(raw)
            val root = tokenizer.nextValue()
            require(root is JSONObject && tokenizer.nextClean() == '\u0000' && root.opt("version") == 1)
            require(root.opt("host") is String && root.opt("serverCertificateSha256") is String)
            AtvConnection(normalizeAtvHost(root.getString("host")), root.getString("serverCertificateSha256"))
        } catch (_: Exception) {
            throw IOException("保存したAndroid TVの接続設定を読めません。もう一度ペアリングしてください。")
        }
    }

    fun save(deviceId: String, connection: AtvConnection) = synchronized(preferences) {
        val key = preferenceKey(deviceId)
        val canonical = AtvConnection(normalizeAtvHost(connection.host), connection.serverCertificateSha256)
        val raw = JSONObject().put("version", 1).put("host", canonical.host)
            .put("serverCertificateSha256", canonical.serverCertificateSha256).toString()
        if (!preferences.edit().putString(key, raw).commit()) throw IOException("Android TVとの接続設定を保存できませんでした。")
    }

    fun remove(deviceId: String) = synchronized(preferences) {
        if (!preferences.edit().remove(preferenceKey(deviceId)).commit()) throw IOException("Android TVとの接続設定を削除できませんでした。")
    }

    private fun preferenceKey(deviceId: String): String {
        require(deviceId.isNotBlank()) { "機器を選択してください。" }
        val bytes = MessageDigest.getInstance("SHA-256").digest(deviceId.toByteArray(Charsets.UTF_8))
        return "atv_" + bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    companion object {
        const val PREFERENCES_NAME = "lami_android_tv_remote_connections"
    }
}
