package io.github.ninbyo02.lami.ui.components

import android.os.SystemClock
import io.github.ninbyo02.lami.api.bearerToken
import io.github.ninbyo02.lami.api.serverHttpClient
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import io.github.ninbyo02.lami.viewmodels.parseConnectionUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

private val latencyClient = serverHttpClient(connectTimeoutMs = 1_500, readTimeoutMs = 1_500)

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
        try {
            val normalized = parseConnectionUrl(baseUrl) ?: return@withContext null
            val config = if (provider.usesOpenAiCompatibleApi()) provider.toOpenAiCompatibleConfig(normalized.toString(), strata) else null
            val requestUrl = config?.let { "${it.baseUrl}models" } ?: "${normalized.toString().trimEnd('/')}/api/tags"
            val apiKey = if (config != null) config.defaultApiKey else strata.apiKeyFor(baseUrl)
            val request = Request.Builder().url(requestUrl).header("Accept", "application/json").bearerToken(apiKey).build()
            val startMs = SystemClock.elapsedRealtime()
            latencyClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}
