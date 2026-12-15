package io.github.ninbyo02.lami.sesame

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink

/** This client only targets the official SESAME OS3 REST endpoint. */
internal class SesameApiClient(
    private val callFactory: Call.Factory = createSesameHttpClient(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SesameApi {
    override suspend fun getStatus(config: SesameConfig): SesameSnapshot = safely {
        val request = requestBuilder(config).get().build()
        awaitResponse(request) { response ->
            val body = response.body ?: throw invalidStatus()
            if (body.contentLength() > MAX_STATUS_BYTES) throw invalidStatus()
            val source = body.source()
            if (source.request(MAX_STATUS_BYTES + 1)) throw invalidStatus()
            parseSesameSnapshot(source.readUtf8(), nowMs(), response.headers.getDate("Date")?.time)
        }
    }

    override suspend fun sendCommand(config: SesameConfig, action: SesameAction): Unit = safely {
        val requestBuilder = requestBuilder(config, "/cmd")
        if (config.secretKey.trim().isEmpty()) {
            throw SesameApiException("操作するにはシークレットキーを登録してください。")
        }
        val signature = SesameCmac.sign(config.secretKey.trim(), nowMs() / 1_000)
        // LAMI is four UTF-8 bytes, within the official 21-byte history limit.
        val json = "{\"cmd\":" + action.command +
            ",\"history\":\"TEFNSQ==\",\"sign\":\"" + signature + "\"}"
        val delegate = json.toRequestBody("application/json; charset=utf-8".toMediaType())
        val body = object : RequestBody() {
            override fun contentType() = delegate.contentType()
            override fun contentLength() = delegate.contentLength()
            override fun writeTo(sink: BufferedSink) = delegate.writeTo(sink)
            // Also prevents HTTP follow-ups (such as 503 Retry-After: 0) from replaying a command.
            override fun isOneShot() = true
        }
        awaitResponse(requestBuilder.post(body).build()) {
            // A 2xx response acknowledges the request, not the physical lock position.
            Unit
        }
    }

    private fun requestBuilder(config: SesameConfig, suffix: String = ""): Request.Builder {
        validateSesameConfig(config)?.let { throw SesameApiException(it) }
        val uuid = normalizeSesameDeviceId(config.deviceId) ?: throw SesameApiException("UUIDを確認してください。")
        return Request.Builder()
            .url(OFFICIAL_ENDPOINT + uuid + suffix)
            .header("x-api-key", config.apiKey.trim())
            .header("Accept", "application/json")
    }

    private suspend fun <T> safely(block: suspend () -> T): T = withContext(ioDispatcher) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (safe: SesameApiException) {
            throw safe
        } catch (_: Exception) {
            // Never retain an exception cause that could include request headers or a response body.
            throw communicationFailure()
        }
    }

    private suspend fun <T> awaitResponse(
        request: Request,
        read: (Response) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val call = callFactory.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        try {
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(communicationFailure())
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val value = response.use {
                            if (!continuation.isActive) return
                            if (!it.isSuccessful) throw httpFailure(it.code)
                            read(it)
                        }
                        if (continuation.isActive) continuation.resume(value)
                    } catch (cancelled: CancellationException) {
                        continuation.cancel(cancelled)
                    } catch (safe: SesameApiException) {
                        if (continuation.isActive) continuation.resumeWithException(safe)
                    } catch (_: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(communicationFailure())
                    }
                }
            })
        } catch (cancelled: CancellationException) {
            call.cancel()
            continuation.cancel(cancelled)
        } catch (_: Exception) {
            call.cancel()
            if (continuation.isActive) continuation.resumeWithException(communicationFailure())
        }
    }

    private companion object {
        const val OFFICIAL_ENDPOINT = "https://app.candyhouse.co/api/sesame2/"
        const val MAX_STATUS_BYTES = 65_536L
    }
}

internal fun createSesameHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .callTimeout(10, TimeUnit.SECONDS)
    .connectTimeout(4, TimeUnit.SECONDS)
    .readTimeout(5, TimeUnit.SECONDS)
    .writeTimeout(5, TimeUnit.SECONDS)
    .retryOnConnectionFailure(false)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

/**
 * The official timestamp example is Unix seconds despite being labelled milliseconds.
 * Accept either integral seconds or milliseconds; never substitute the fetch time.
 */
internal fun parseSesameSnapshot(json: String, receivedAtMs: Long, serverDateMs: Long? = null): SesameSnapshot {
    try {
        var lockState = SesameLockState.UNKNOWN
        var batteryPercent: Int? = null
        var batteryVoltage: Double? = null
        var observedAtMs: Long? = null
        var wifiConnected: Boolean? = null
        val seen = mutableSetOf<String>()
        JsonReader(StringReader(json)).use { reader ->
            reader.isLenient = false
            if (reader.peek() != JsonToken.BEGIN_OBJECT) throw invalidStatus()
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                // Conflicting copies of a known field are not a trustworthy status.
                if (name in STATUS_FIELDS && !seen.add(name)) throw invalidStatus()
                when (name) {
                    "CHSesame2Status" -> {
                        lockState = when (reader.readStringOnly()) {
                            "locked" -> SesameLockState.LOCKED
                            "unlocked" -> SesameLockState.UNLOCKED
                            "moved" -> SesameLockState.MOVED
                            else -> SesameLockState.UNKNOWN
                        }
                    }
                    "batteryPercentage" -> {
                        val value = reader.readNumberOnly()
                        batteryPercent = value?.takeIf {
                            it.isFinite() && it in 0.0..100.0 && it % 1.0 == 0.0
                        }?.toInt()
                    }
                    "batteryVoltage" -> {
                        batteryVoltage = reader.readNumberOnly()?.takeIf { it.isFinite() && it in 0.0..20.0 }
                    }
                    "timestamp" -> {
                        val token = reader.peek()
                        observedAtMs = if (token == JsonToken.NUMBER || token == JsonToken.STRING) {
                            parseSesameTimestamp(reader.nextString())
                        } else {
                            reader.skipValue()
                            null
                        }
                    }
                    "wm2State" -> {
                        wifiConnected = if (reader.peek() == JsonToken.BOOLEAN) reader.nextBoolean()
                            else { reader.skipValue(); null }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) throw invalidStatus()
        }
        return SesameSnapshot(lockState, batteryPercent, batteryVoltage, observedAtMs, receivedAtMs, wifiConnected, serverDateMs)
    } catch (safe: SesameApiException) {
        throw safe
    } catch (_: Exception) {
        throw invalidStatus()
    }
}

private val STATUS_FIELDS = setOf("CHSesame2Status", "batteryPercentage", "batteryVoltage", "timestamp", "wm2State")

private fun JsonReader.readStringOnly(): String? =
    if (peek() == JsonToken.STRING) nextString() else { skipValue(); null }

private fun JsonReader.readNumberOnly(): Double? =
    if (peek() == JsonToken.NUMBER) nextString().takeIf { it.length <= 64 }?.toDoubleOrNull()
    else { skipValue(); null }

private fun parseSesameTimestamp(raw: String): Long? {
    val value = raw.toLongOrNull() ?: return null
    return when (value) {
        in 1_000_000_000L..9_999_999_999L -> value * 1_000L
        in 1_000_000_000_000L..9_999_999_999_999L -> value
        else -> null
    }
}

private fun invalidStatus() = SesameApiException("セサミの状態を読み取れませんでした。状態を再確認してください。")

private fun communicationFailure() = SesameApiException("セサミと通信できませんでした。状態を再確認してください。")

private fun httpFailure(code: Int) = SesameApiException(
    when (code) {
        401, 403 -> "セサミのAPIキーまたは登録情報を確認してください。"
        404 -> "セサミが見つかりません。UUIDと登録情報を確認してください。"
        408, 504 -> "セサミの応答が間に合いませんでした。状態を再確認してください。"
        429 -> "セサミへのアクセスが制限されています。少し待ってから状態を再確認してください。"
        else -> "セサミへの要求を受け付けられませんでした。状態を再確認してください。"
    },
)
