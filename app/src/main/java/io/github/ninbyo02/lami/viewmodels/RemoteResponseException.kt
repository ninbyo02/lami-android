package io.github.ninbyo02.lami.viewmodels

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.json.JSONException
import org.json.JSONObject

internal class RemoteResponseException(
    val reason: Reason,
    val httpStatus: Int? = null,
) : IOException(reason.userMessage + httpStatus?.let { "（HTTP $it）" }.orEmpty()) {
    enum class Reason(val userMessage: String) {
        HTTP_ERROR("サーバーがリクエストを処理できませんでした"),
        GPU_BUSY("サーバーのGPUは別の処理で使用中です。完了後にもう一度話してください。"),
        SERVER_ERROR("サーバーが応答の生成中にエラーを返しました"),
        INVALID_JSON("サーバーの応答形式を読み取れませんでした"),
        INCOMPLETE_STREAM("サーバーの応答が途中で終了しました"),
        EMPTY_RESPONSE("サーバーから空の応答が返りました"),
        RESPONSE_TOO_LARGE("サーバーの応答がサイズ上限を超えました"),
        EMPTY_TRANSCRIPT("動画の音声の文字起こしを取得できませんでした"),
        VIDEO_UNSUPPORTED("現在のモデルまたはサーバーが動画を受け付けませんでした。Lami コントロールで対応状況を確認してください"),
        CONNECTION("サーバーに接続できませんでした。接続先を確認してください。"),
        TIMEOUT("サーバーの応答がタイムアウトしました"),
        TRANSPORT("サーバーから応答を取得できませんでした"),
    }
}

internal fun remoteHttpResponseException(status: Int, body: String?): RemoteResponseException {
    val json = body?.let { runCatching { JSONObject(it) }.getOrNull() }
    val error = json?.optJSONObject("error")
    val code = error?.optString("code")?.takeIf(String::isNotBlank)
        ?: error?.optString("type")?.takeIf(String::isNotBlank)
        ?: json?.optString("code")
    val reason = if (status in setOf(409, 429, 503) && code in setOf("gpu_busy", "gpu_queue_full", "gpu_memory_busy")) {
        RemoteResponseException.Reason.GPU_BUSY
    } else RemoteResponseException.Reason.HTTP_ERROR
    return RemoteResponseException(reason, status)
}

internal fun IOException.toRemoteResponseException(): RemoteResponseException = when (this) {
    is RemoteResponseException -> this
    is ConnectException, is UnknownHostException -> RemoteResponseException(RemoteResponseException.Reason.CONNECTION)
    is SocketTimeoutException -> RemoteResponseException(RemoteResponseException.Reason.TIMEOUT)
    else -> RemoteResponseException(RemoteResponseException.Reason.TRANSPORT)
}

internal fun parseRemoteResponseJson(body: String): JSONObject = try {
    JSONObject(body)
} catch (_: JSONException) {
    // JSONObject can include the input in its exception message.
    throw RemoteResponseException(RemoteResponseException.Reason.INVALID_JSON)
}

internal fun Exception.remoteFailureLogDetails(): String = when (this) {
    is RemoteResponseException -> "reason=$reason" + httpStatus?.let { " httpStatus=$it" }.orEmpty()
    else -> "type=${javaClass.simpleName}"
}
