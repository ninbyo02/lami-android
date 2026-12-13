package io.github.ninbyo02.lami.ui.components

import android.os.SystemClock
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class ConnectionMeasurement(val latencyMs: Long?, val checkedAtEpochMs: Long)

internal fun connectionMeasurementLabel(measurement: ConnectionMeasurement?): String = when {
    measurement == null -> "接続中"
    measurement.latencyMs == null -> "接続失敗"
    else -> "接続OK"
}

internal suspend fun measureConnectionLatency(
    baseUrl: String,
    provider: RemoteProvider,
    strata: StrataConnectionSettings = StrataConnectionSettings(),
): Long? {
    if (baseUrl.isBlank()) return null
    return withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val config = if (provider.usesOpenAiCompatibleApi()) provider.toOpenAiCompatibleConfig(baseUrl, strata) else null
            val requestUrl = config?.let { "${it.baseUrl}models" } ?: "${baseUrl.trim().trimEnd('/')}/api/tags"
            connection = (URL(requestUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1500
                readTimeout = 1500
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                val apiKey = if (config != null) config.defaultApiKey else strata.apiKeyFor(baseUrl)
                apiKey?.let {
                    setRequestProperty("Authorization", "Bearer $it")
                }
                useCaches = false
            }
            val startMs = SystemClock.elapsedRealtime()
            connection.connect()
            if (connection.responseCode !in 200..299) return@withContext null
            connection.inputStream.close()
            (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}
