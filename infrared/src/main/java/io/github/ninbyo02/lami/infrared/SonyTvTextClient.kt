package io.github.ninbyo02.lami.infrared

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Credentials belong only to the private connection store, never to the exported remote JSON. */
data class SonyTvConnection(val host: String, val preSharedKey: String) {
    init {
        sonyTvOrigin(host)
        require(preSharedKey.length <= 256 && preSharedKey.all { it.code in 0x20..0x7e }) {
            "事前共有キーは256文字以内の半角英数字・記号で入力してください。"
        }
    }

    override fun toString(): String = "SonyTvConnection(host=$host, preSharedKey=***)"
}

enum class SonyTvTextErrorKind {
    AUTHENTICATION, UNSUPPORTED, KEYBOARD_INACTIVE, HTTP, INVALID_RESPONSE,
    CONNECTION, TIMEOUT, RESPONSE_TOO_LARGE,
}

/** Server text and original request contents are deliberately excluded from exception messages. */
class SonyTvTextException(
    message: String,
    val kind: SonyTvTextErrorKind,
    val httpStatus: Int? = null,
    val apiCode: Int? = null,
) : IOException(message)

/**
 * Sony's documented text-input API, separate from infrared playback.
 * checkTextInputSupport only inspects advertised methods; it does not validate a key, activate a
 * keyboard, or submit text. sendText is one explicit write, with no automatic retry or submit key.
 * https://pro-bravia.sony.net/ja/remote-display-control/rest-api/reference/#settextform-v10
 * Common method inspection and X-Auth-PSK:
 * https://pro.sony/s3/cms-static-content/file/25/1237492002825.pdf (section 6)
 */
class SonyTvTextClient internal constructor(
    private val settings: SonyTvConnection,
    private val connectTimeoutMillis: Int,
    private val readTimeoutMillis: Int,
) {
    constructor(connection: SonyTvConnection) : this(connection, 4_000, 6_000)

    val endpoint: String = sonyTvOrigin(settings.host).resolve("/sony/appControl").toASCIIString()
    private val nextId = AtomicInteger(0)

    init {
        require(connectTimeoutMillis > 0 && readTimeoutMillis > 0)
    }

    fun checkTextInputSupport() {
        val response = call("getMethodTypes", JSONArray().put("1.0"))
        // Sony's common introspection method uses plural "results". Some firmware uses result.
        val hasResults = response.has("results")
        val hasResult = response.has("result")
        if (hasResults == hasResult) throw invalidResponse()
        var methods = response.opt(if (hasResults) "results" else "result") as? JSONArray
            ?: throw invalidResponse()
        // Also accept one result-list envelope while validating every method tuple below.
        if (methods.length() == 1 && methods.opt(0) is JSONArray &&
            (methods.opt(0) as JSONArray).opt(0) is JSONArray) methods = methods.getJSONArray(0)
        var supportsText = false
        for (index in 0 until methods.length()) {
            val method = methods.opt(index) as? JSONArray ?: throw invalidResponse()
            if (method.length() != 4 || method.opt(0) !is String || method.opt(1) !is JSONArray ||
                method.opt(2) !is JSONArray || method.opt(3) !is String) throw invalidResponse()
            if (method.getString(0) == "setTextForm" && method.getString(3) == "1.0") supportsText = true
        }
        if (!supportsText) throw SonyTvTextException(
            "このTVは文字入力API（setTextForm 1.0）に対応していません。赤外線ボタンは引き続き使えます。",
            SonyTvTextErrorKind.UNSUPPORTED,
        )
    }

    fun sendText(text: String) {
        require(text.isNotBlank()) { "TVに入力する文字を確認してください。" }
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_TEXT_BYTES) { "TVに入力する文字が長すぎます（上限16 KiB）。" }
        val response = call("setTextForm", JSONArray().put(text))
        val result = response.opt("result") as? JSONArray ?: throw invalidResponse()
        if (result.length() != 1 || !isInteger(result.opt(0), 0)) throw invalidResponse()
    }

    private fun call(method: String, params: JSONArray): JSONObject {
        val id = nextId.updateAndGet { if (it == Int.MAX_VALUE) 1 else it + 1 }
        val body = JSONObject().put("method", method).put("id", id).put("params", params)
            .put("version", "1.0").toString().toByteArray(Charsets.UTF_8)
        var connection: HttpURLConnection? = null
        try {
            connection = URI(endpoint).toURL().openConnection() as HttpURLConnection
            connection.connectTimeout = connectTimeoutMillis
            connection.readTimeout = readTimeoutMillis
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = "POST"
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (settings.preSharedKey.isNotEmpty()) connection.setRequestProperty("X-Auth-PSK", settings.preSharedKey)
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status == 401 || status == 403) {
                throw SonyTvTextException(
                    "TVの認証に失敗しました。TVのIPコントロール設定と事前共有キーを確認してください。",
                    SonyTvTextErrorKind.AUTHENTICATION, httpStatus = status,
                )
            }
            if (status !in 200..299) throw SonyTvTextException(
                "TVがHTTP $status を返しました。接続先とIPコントロールの対応状況を確認してください。",
                SonyTvTextErrorKind.HTTP, httpStatus = status,
            )
            if (connection.contentLengthLong > MAX_RESPONSE_BYTES) throw responseTooLarge()
            val bytes = connection.inputStream.use(::readBounded)
            val response = try {
                val tokenizer = JSONTokener(bytes.toString(Charsets.UTF_8))
                val root = tokenizer.nextValue()
                if (root !is JSONObject || tokenizer.nextClean() != '\u0000') throw invalidResponse()
                root
            } catch (_: JSONException) { throw invalidResponse() }
            if (!isInteger(response.opt("id"), id)) throw invalidResponse()
            if (response.has("error")) {
                val error = response.opt("error") as? JSONArray ?: throw invalidResponse()
                val code = integer(error.opt(0)) ?: throw invalidResponse()
                if (error.length() != 2 || error.opt(1) !is String) throw invalidResponse()
                throw apiError(code, method)
            }
            return response
        } catch (error: SonyTvTextException) {
            throw error
        } catch (_: SocketTimeoutException) {
            throw SonyTvTextException(
                "TVとの通信がタイムアウトしました。電源・同じWi-Fi・接続先を確認してください。",
                SonyTvTextErrorKind.TIMEOUT,
            )
        } catch (_: IOException) {
            throw SonyTvTextException(
                "TVに接続できません。電源・同じWi-Fi・IPアドレスを確認してください。",
                SonyTvTextErrorKind.CONNECTION,
            )
        } finally {
            runCatching { connection?.errorStream?.close() }
            connection?.disconnect()
        }
    }

    private fun apiError(code: Int, method: String): SonyTvTextException = when {
        code == 401 || code == 403 -> SonyTvTextException(
            "TVの認証に失敗しました。TVのIPコントロール設定と事前共有キーを確認してください。",
            SonyTvTextErrorKind.AUTHENTICATION, apiCode = code,
        )
        code == 12 || code == 15 -> SonyTvTextException(
            "このTVは要求した文字入力APIに対応していません。赤外線ボタンは引き続き使えます。",
            SonyTvTextErrorKind.UNSUPPORTED, apiCode = code,
        )
        code == 7 && method == "setTextForm" -> SonyTvTextException(
            "TVの文字入力欄が開いていません。TVで検索欄などを選び、画面にキーボードを表示してから送ってください。",
            SonyTvTextErrorKind.KEYBOARD_INACTIVE, apiCode = code,
        )
        else -> SonyTvTextException(
            "TVが文字入力要求を受け付けませんでした（APIエラー $code）。TVの画面と対応状況を確認してください。",
            SonyTvTextErrorKind.HTTP, apiCode = code,
        )
    }

    private fun readBounded(input: InputStream): ByteArray {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (bytes.size() + count > MAX_RESPONSE_BYTES) throw responseTooLarge()
            bytes.write(buffer, 0, count)
        }
        return bytes.toByteArray()
    }

    private fun invalidResponse() = SonyTvTextException(
        "TVの応答を確認できませんでした。接続先と文字入力APIの対応状況を確認してください。",
        SonyTvTextErrorKind.INVALID_RESPONSE,
    )

    private fun responseTooLarge() = SonyTvTextException(
        "TVの応答が大きすぎます（上限64 KiB）。接続先を確認してください。",
        SonyTvTextErrorKind.RESPONSE_TOO_LARGE,
    )

    private fun isInteger(value: Any?, expected: Int): Boolean = integer(value) == expected
    private fun integer(value: Any?): Int? = when (value) {
        is Int -> value
        is Long -> value.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
        else -> null
    }

    companion object {
        internal const val MAX_RESPONSE_BYTES = 64 * 1024
        internal const val MAX_TEXT_BYTES = 16 * 1024
    }
}

/** Only a server origin is accepted: credentials can never be supplied by a URL or redirected. */
internal fun sonyTvOrigin(input: String): URI {
    val address = Normalizer.normalize(input, Normalizer.Form.NFKC).trim()
    require(address.isNotEmpty() && address.none { it.isWhitespace() || it.isISOControl() }) {
        "TVのIPアドレスまたはホスト名を入力してください。"
    }
    val uri = try { URI(if (address.contains("://")) address else "http://$address") }
        catch (_: Exception) { throw IllegalArgumentException("TVのアドレスの形式が不正です。") }
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    require(scheme in listOf("http", "https") && !uri.host.isNullOrBlank()) {
        "TVのアドレスはIP / ホスト名、またはhttp(s)://ホスト名[:ポート]で入力してください。"
    }
    require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
        (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/")) {
        "TVのアドレスにユーザー情報・パス・クエリ・フラグメントは指定できません。"
    }
    require(uri.port == -1 || uri.port in 1..65535) { "ポート番号は1〜65535で指定してください。" }
    require(!uri.rawAuthority.endsWith(":")) { "ポート番号を入力してください。" }
    return URI(scheme, null, uri.host, uri.port, null, null, null)
}
