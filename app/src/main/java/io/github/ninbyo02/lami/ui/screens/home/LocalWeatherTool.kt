package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.net.ConnectivityManager
import java.time.temporal.ChronoUnit

/** An active route may still fail to reach the forecast provider. */
internal fun hasWeatherNetwork(context: Context): Boolean = try {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    manager == null || manager.activeNetwork != null
} catch (_: SecurityException) {
    true
}

internal sealed interface LocalWeatherToolResult {
    data class Success(
        val forecast: LocalWeatherForecast,
        val usedLastKnownLocation: Boolean = false,
    ) : LocalWeatherToolResult

    data object Offline : LocalWeatherToolResult
    data object NeedsLocation : LocalWeatherToolResult
    data object Unavailable : LocalWeatherToolResult
    data object UnsupportedDate : LocalWeatherToolResult
}

internal object LocalWeatherTool {
    const val NAME = "get_weather_forecast"

    suspend fun execute(
        request: LocalWeatherRequest,
        location: suspend () -> LocalWeatherLocation?,
        isNetworkAvailable: () -> Boolean,
        namedForecast: suspend (String, Int) -> LocalWeatherForecast? = LocalWeatherClient::forecast,
        locatedForecast: suspend (LocalWeatherLocation, Int) -> LocalWeatherForecast? = LocalWeatherClient::forecastAround,
    ): LocalWeatherToolResult {
        if (request.dayOffset !in 0..2) return LocalWeatherToolResult.UnsupportedDate
        if (!isNetworkAvailable()) return LocalWeatherToolResult.Offline

        val place = request.place
        if (place != null) {
            return forecastForRequest(request, isNetworkAvailable) { offset -> namedForecast(place, offset) }
        }

        val fix = location() ?: return if (isNetworkAvailable()) {
            LocalWeatherToolResult.NeedsLocation
        } else {
            LocalWeatherToolResult.Offline
        }
        if (!isNetworkAvailable()) return LocalWeatherToolResult.Offline
        return forecastForRequest(request, isNetworkAvailable, fix.usedLastKnownLocation) { offset ->
            locatedForecast(fix, offset)
        }
    }

    private suspend fun forecastForRequest(
        request: LocalWeatherRequest,
        isNetworkAvailable: () -> Boolean,
        usedLastKnownLocation: Boolean = false,
        fetch: suspend (Int) -> LocalWeatherForecast?,
    ): LocalWeatherToolResult {
        val first = fetch(request.dayOffset) ?: return unavailable(isNetworkAvailable)
        val date = request.targetDate
        if (date == null || first.date == date) return LocalWeatherToolResult.Success(first, usedLastKnownLocation)

        // The destination may use a different calendar day from the previous forecast's area.
        val correctedOffset = request.dayOffset + ChronoUnit.DAYS.between(first.date, date)
        if (correctedOffset !in 0L..2L) return LocalWeatherToolResult.UnsupportedDate
        if (!isNetworkAvailable()) return LocalWeatherToolResult.Offline
        val corrected = fetch(correctedOffset.toInt()) ?: return unavailable(isNetworkAvailable)
        if (corrected.date != date) return LocalWeatherToolResult.Unavailable
        return LocalWeatherToolResult.Success(corrected, usedLastKnownLocation)
    }

    private fun unavailable(isNetworkAvailable: () -> Boolean): LocalWeatherToolResult =
        if (isNetworkAvailable()) LocalWeatherToolResult.Unavailable else LocalWeatherToolResult.Offline
}
