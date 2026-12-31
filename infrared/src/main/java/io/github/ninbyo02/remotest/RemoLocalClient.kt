package io.github.ninbyo02.remotest

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.text.Normalizer
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

enum class RemoErrorKind { HTTP, TIMEOUT, CONNECTION, INVALID_RESPONSE, RESPONSE_TOO_LARGE }

enum class RemoLocalDiagnosticStatus { SIGNAL_AVAILABLE, EMPTY_BUFFER, REACHABLE_NO_SIGNAL, REACHABLE_INVALID_SIGNAL }

data class RemoLocalDiagnostic(
    val status: RemoLocalDiagnosticStatus,
    val endpoint: String,
    val httpStatus: Int,
    val message: String,
    val connected: Boolean = true,
)

data class RemoHttpResponse(
    val method: String,
    val statusCode: Int,
    val contentType: String?,
    val server: String?,
    val body: String,
    val contentLength: Long? = null,
    val receivedBytes: Int = body.toByteArray(Charsets.UTF_8).size,
)

class RemoException(
    message: String,
    cause: Throwable? = null,
    val kind: RemoErrorKind,
    val httpStatus: Int? = null,
    val response: RemoHttpResponse? = null,
) : IOException(message, cause)

/**
 * A blocking client for the documented Nature Remo Local API. Call it off the main thread.
 * GET returns the latest buffered signal; it does not prove that a new signal was received.
 * https://local-swagger.nature.global/swagger.yml
 */
class RemoLocalClient(host: String, private val onResponse: ((RemoHttpResponse) -> Unit)? = null) {
    val endpoint: String = messagesUrl(host).toExternalForm()

    /** Empty HTTP bodies, null, and {} mean no buffered signal in this test client. */
    fun receive(): RemoSignal? {
        val response = request("GET")
        val body = response.body.trim()
        if (body.isEmpty() || body == "null") return null
        // Avoid regex syntax differences between desktop Java and Android's ICU engine.
        if (body.startsWith("{") && body.endsWith("}") && body.substring(1, body.lastIndex).isBlank()) return null
        return try {
            RemoSignal.parse(body)
        } catch (error: IllegalArgumentException) {
            throw RemoException(
                "接続先から応答は届きましたが、赤外線信号を読み取れませんでした。${error.message} " +
                    "元のリモコンをRemoへ向けて短く押し、再取得してください。",
                error,
                RemoErrorKind.INVALID_RESPONSE,
                httpStatus = response.statusCode,
                response = response,
            )
        }
    }

    fun send(signal: RemoSignal, additionalQuietUs: Int = 0) {
        send(signal, additionalQuietUs, null)
    }

    internal fun send(signal: RemoSignal, additionalQuietUs: Int, trace: RemoTransportTrace?) {
        require(additionalQuietUs >= 0)
        try {
            request("POST", signal.toJson().toByteArray(Charsets.UTF_8), trace)
        } finally {
            // A HTTP acknowledgement is not an optical-completion notification. Keep the caller's
            // operation lock while this one waveform can still be playing; never send another copy.
            RemoSendWindow().await(signal, additionalQuietUs)
        }
    }

    /** Check the HTTP connection without reading a learned signal or sending infrared. */
    internal fun confirmSendConnection() {
        try {
            probeClient.newCall(localRequest().get().build()).execute().use { response ->
                val emptyRemo = response.code == 404 && response.header("Server").orEmpty().startsWith("Remo/")
                if (!response.isSuccessful && !emptyRemo) {
                    throw RemoException("Nature RemoがHTTP ${response.code}を返しました。接続先を確認してください。",
                        kind = RemoErrorKind.HTTP, httpStatus = response.code)
                }
            }
        } catch (error: RemoException) {
            throw error
        } catch (error: InterruptedIOException) {
            throw RemoException("Nature Remoの接続確認がタイムアウトしました。", error, RemoErrorKind.TIMEOUT)
        } catch (error: IOException) {
            throw RemoException("Nature Remoの電源、Wi-Fi、接続先を確認してください。", error, RemoErrorKind.CONNECTION)
        }
    }

    /** Read-only reachability check. A successful GET never proves that IR can be sent or received by an appliance. */
    fun diagnose(): RemoLocalDiagnostic {
        val response = try { request("GET") } catch (error: RemoException) {
            val received = error.response
            if (received?.method == "GET" && received.statusCode == 404 && received.server.orEmpty().startsWith("Remo/"))
                return RemoLocalDiagnostic(RemoLocalDiagnosticStatus.REACHABLE_NO_SIGNAL, endpoint, 404,
                    "Remoに接続できました。受信データは取得できませんでした（HTTP 404）。赤外線は送信していません。")
            throw error
        }
        val body = response.body.trim()
        val empty = body.isEmpty() || body == "null" ||
            (body.startsWith("{") && body.endsWith("}") && body.substring(1, body.lastIndex).isBlank())
        val confirmedRemo = response.server.orEmpty().startsWith("Remo/")
        if (empty && confirmedRemo) return RemoLocalDiagnostic(RemoLocalDiagnosticStatus.EMPTY_BUFFER, endpoint,
            response.statusCode, "Remoに接続できました。保存された受信信号はありません。赤外線は送信していません。")
        try {
            RemoSignal.parse(response.body)
            return RemoLocalDiagnostic(RemoLocalDiagnosticStatus.SIGNAL_AVAILABLE, endpoint, response.statusCode,
                "Remoの受信信号を読み取れました。新しい信号の受信や家電の動作を確認した意味ではありません。赤外線は送信していません。")
        } catch (error: IllegalArgumentException) {
            if (confirmedRemo) return RemoLocalDiagnostic(RemoLocalDiagnosticStatus.REACHABLE_INVALID_SIGNAL, endpoint,
                response.statusCode, "Remoに接続できました。最新の受信バッファは読み取れませんが、LAMIの登録済みボタンを検査した結果ではありません。赤外線は送信していません。")
            throw RemoException("接続先からNature Remoの応答を確認できませんでした。接続先を確認してください。", error,
                RemoErrorKind.INVALID_RESPONSE, response.statusCode, response)
        }
    }

    private fun request(method: String, body: ByteArray? = null, trace: RemoTransportTrace? = null): RemoHttpResponse {
        var connection: HttpURLConnection? = null
        try {
            if (body != null) return postOnce(body, trace)
            connection = URL(endpoint).openConnection() as HttpURLConnection
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = method
            // Required by every Local API endpoint. Do not send Expect: 100-continue.
            connection.setRequestProperty("X-Requested-With", "curl")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Connection", "close")
            val status = connection.responseCode
            if (connection.contentLengthLong > MAX_RESPONSE_BYTES) throw responseTooLarge()
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val bytes = stream?.use { readBounded(it) } ?: ByteArray(0)
            val response = RemoHttpResponse(
                method, status, connection.contentType, connection.getHeaderField("Server"),
                bytes.toString(Charsets.UTF_8),
                contentLength = connection.contentLengthLong.takeIf { it >= 0 },
                receivedBytes = bytes.size,
            )
            return checkedResponse(response)
        } catch (error: RemoException) {
            throw error
        } catch (error: SocketTimeoutException) {
            throw RemoException(
                "Remo との通信がタイムアウトしました。同じ Wi-Fi に接続しているか、IP アドレスを確認してください。",
                error, RemoErrorKind.TIMEOUT,
            )
        } catch (error: IOException) {
            val sendDetail = if (method == "POST") error.localizedMessage?.let { " ($it)" }.orEmpty() else ""
            throw RemoException(
                "Remo に接続できません。電源・同じ Wi-Fi・IP アドレスを確認してください。" + sendDetail,
                error, RemoErrorKind.CONNECTION,
            )
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Buffered HTTP/1.1 output for old Remo firmware: a fixed byte length, bare JSON media type,
     * and a fresh connection. Unlike HttpURLConnection's streaming output, small request headers
     * and bodies can be flushed together. TCP packet boundaries are not part of the API contract.
     */
    private fun postOnce(bytes: ByteArray, trace: RemoTransportTrace?): RemoHttpResponse {
        val body = object : RequestBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = bytes.size.toLong()
            // Also prohibits follow-ups such as a 503 with Retry-After: 0 from replaying this POST.
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
        }
        val request = localRequest().post(body).build()
        val builder = postClient.newBuilder().socketFactory(CompleteRemoRequestSocketFactory(bytes.size, trace))
        if (trace != null) builder.eventListener(trace)
        val client = builder.build()
        return client.newCall(request).execute().use { result ->
            val length = result.body?.contentLength()?.takeIf { it >= 0 }
            if (length != null && length > MAX_RESPONSE_BYTES) throw responseTooLarge()
            val received = result.body?.byteStream()?.use(::readBounded) ?: ByteArray(0)
            checkedResponse(RemoHttpResponse("POST", result.code, result.header("Content-Type"),
                result.header("Server"), received.toString(Charsets.UTF_8), length, received.size))
        }
    }

    private fun localRequest() = Request.Builder().url(endpoint)
        .header("X-Requested-With", "curl")
        .header("Connection", "close")

    private fun checkedResponse(response: RemoHttpResponse): RemoHttpResponse {
        // Diagnostic storage must not change the result of a physical operation.
        runCatching { onResponse?.invoke(response) }
        if (response.statusCode !in 200..299) {
            val confirmedRemoReceive = response.method == "GET" && response.statusCode == 404 &&
                response.server.orEmpty().startsWith("Remo/")
            val message = if (confirmedRemoReceive) {
                "Remo に接続しましたが、受信データを取得できませんでした（HTTP 404）。" +
                    "元のリモコンを Remo に向けてボタンを押し、再取得してください。"
            } else "Remo が HTTP ${response.statusCode} を返しました。IP アドレスと Local API の対応状況を確認してください。"
            throw RemoException(message, kind = RemoErrorKind.HTTP,
                httpStatus = response.statusCode, response = response)
        }
        return response
    }

    private fun readBounded(stream: InputStream): ByteArray {
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = stream.read(buffer)
            if (count == -1) break
            if (result.size() + count > MAX_RESPONSE_BYTES) throw responseTooLarge()
            result.write(buffer, 0, count)
        }
        return result.toByteArray()
    }

    private fun responseTooLarge() = RemoException(
        "Remo の応答が大きすぎます（上限 512 KiB）。接続先を確認してください。",
        kind = RemoErrorKind.RESPONSE_TOO_LARGE,
    )

    companion object {
        internal const val TIMEOUT_MS = 5_000
        internal const val MAX_RESPONSE_BYTES = 512 * 1024
        private val postClient = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false)
            // The Local API always returns JSON. Avoid optional headers on memory-limited legacy servers.
            .addNetworkInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().removeHeader("Accept-Encoding").removeHeader("User-Agent").build())
            }
            .connectTimeout(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(15, TimeUnit.SECONDS).build()
        private val probeClient = postClient.newBuilder().callTimeout(2, TimeUnit.SECONDS).build()

        private fun messagesUrl(input: String): URL {
            // Some Japanese keyboards produce full-width digits and punctuation in an IP address.
            val address = Normalizer.normalize(input, Normalizer.Form.NFKC).trim()
            require(address.isNotEmpty() && address.none { it.isWhitespace() || it.isISOControl() }) {
                "Remo の IP アドレスまたはホスト名を入力してください。"
            }
            val uri = try {
                URI(if (address.contains("://")) address else "http://$address")
            } catch (error: Exception) {
                throw IllegalArgumentException("Remo のアドレスの形式が不正です。", error)
            }
            require(uri.scheme.equals("http", ignoreCase = true) && !uri.host.isNullOrBlank()) {
                "Remo のアドレスは IP / ホスト名、または http://ホスト名[:ポート] で入力してください。"
            }
            require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/")) {
                "Remo のアドレスにユーザー情報・パス・クエリ・フラグメントは指定できません。"
            }
            require(uri.port == -1 || uri.port in 1..65535) { "ポート番号は 1〜65535 で指定してください。" }
            require(!uri.rawAuthority.endsWith(":")) { "ポート番号を入力してください。" }
            return URI("http", null, uri.host, uri.port, "/messages", null, null).toURL()
        }
    }
}
