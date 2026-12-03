package io.github.ninbyo02.lami.ui.screens.home

import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LocalWeatherToolTest {
    @Test
    fun rejectsUnsupportedDateBeforeCheckingTheNetworkOrLocation() = runBlocking {
        assertEquals(
            LocalWeatherToolResult.UnsupportedDate,
            LocalWeatherTool.execute(
                LocalWeatherRequest(null, -1),
                location = { error("Location must not be used") },
                isNetworkAvailable = { error("Network must not be checked") },
            ),
        )
    }

    @Test
    fun skipsLocationAndProviderWhenOffline() = runBlocking {
        assertEquals(
            LocalWeatherToolResult.Offline,
            LocalWeatherTool.execute(
                LocalWeatherRequest(null, 1),
                location = { error("Location must not be used") },
                isNetworkAvailable = { false },
                locatedForecast = { _, _ -> error("Provider must not be used") },
            ),
        )
    }

    @Test
    fun usesNamedPlaceWithoutRequestingLocation() = runBlocking {
        val result = LocalWeatherTool.execute(
            LocalWeatherRequest("東京", 1),
            location = { error("Location must not be used") },
            isNetworkAvailable = { true },
            namedForecast = { place, day ->
                assertEquals("東京", place)
                assertEquals(1, day)
                forecast
            },
        )
        assertEquals(LocalWeatherToolResult.Success(forecast), result)
    }

    @Test
    fun keepsAnInheritedDateWhenDestinationUsesADifferentCalendarDay() = runBlocking {
        val offsets = mutableListOf<Int>()
        val date = forecast.date
        val result = LocalWeatherTool.execute(
            LocalWeatherRequest("San Francisco", 0, targetDate = date),
            location = { error("Location must not be used") },
            isNetworkAvailable = { true },
            namedForecast = { _, day ->
                offsets.add(day)
                forecast.copy(date = date.minusDays(1).plusDays(day.toLong()))
            },
        )
        assertEquals(listOf(0, 1), offsets)
        assertEquals(LocalWeatherToolResult.Success(forecast), result)
    }

    @Test
    fun neverReturnsAnotherDateIfTheProviderCannotSupplyTheInheritedDate() = runBlocking {
        val date = forecast.date.minusDays(1)
        val result = LocalWeatherTool.execute(
            LocalWeatherRequest("東京", 0, targetDate = date),
            location = { error("Location must not be used") },
            isNetworkAvailable = { true },
            namedForecast = { _, day ->
                assertEquals(0, day)
                forecast
            },
        )
        assertEquals(LocalWeatherToolResult.UnsupportedDate, result)
    }

    @Test
    fun requestsALocationWhenNoPlaceOrFixIsAvailable() = runBlocking {
        val result = LocalWeatherTool.execute(
            LocalWeatherRequest(null, 1),
            location = { null },
            isNetworkAvailable = { true },
            locatedForecast = { _, _ -> error("Provider must not be used without a fix") },
        )
        assertEquals(LocalWeatherToolResult.NeedsLocation, result)
    }

    @Test
    fun marksAForecastDerivedFromALastKnownFix() = runBlocking {
        val fix = LocalWeatherLocation(35.68, 139.77, "直近の取得地点周辺", usedLastKnownLocation = true)
        val result = LocalWeatherTool.execute(
            LocalWeatherRequest(null, 2),
            location = { fix },
            isNetworkAvailable = { true },
            locatedForecast = { location, day ->
                assertEquals(fix, location)
                assertEquals(2, day)
                forecast
            },
        )
        assertEquals(LocalWeatherToolResult.Success(forecast, usedLastKnownLocation = true), result)
    }

    @Test
    fun distinguishesProviderFailureFromNetworkLoss() = runBlocking {
        var connected = true
        suspend fun execute(lookup: suspend (String, Int) -> LocalWeatherForecast?) = LocalWeatherTool.execute(
            LocalWeatherRequest("東京", 0),
            location = { error("Location must not be used") },
            isNetworkAvailable = { connected },
            namedForecast = lookup,
        )
        assertEquals(LocalWeatherToolResult.Unavailable, execute { _, _ -> null })
        assertEquals(LocalWeatherToolResult.Offline, execute { _, _ ->
            connected = false
            null
        })
    }

    @Test
    fun preservesCancellationFromTheProvider() = runBlocking {
        val cancellation = CancellationException("stop")
        val failure = try {
            LocalWeatherTool.execute(
                LocalWeatherRequest("東京", 0),
                location = { error("Location must not be used") },
                isNetworkAvailable = { true },
                namedForecast = { _, _ -> throw cancellation },
            )
            null
        } catch (cancelled: CancellationException) {
            cancelled
        }
        assertSame(cancellation, failure)
    }

    private val forecast = LocalWeatherForecast(
        place = "東京地方",
        date = LocalDate.of(2026, 11, 18),
        timeZone = JMA_TIME_ZONE,
        conditions = "くもり",
        highCelsius = null,
        lowCelsius = null,
        maxPrecipitationPercent = null,
    )
}
