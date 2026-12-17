package io.github.ninbyo02.lami.ui.screens.home

import android.os.SystemClock
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.spaces.SpaceStore
import java.io.IOException
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private const val WEATHER_REFRESH_MS = 30 * 60_000L

internal data class SpaceWeatherUi(val place: String?, val forecast: LocalWeatherForecast?, val message: String)

private data class SpaceWeatherReading(
    val forecast: LocalWeatherForecast?,
    val fetchedAt: Long,
    val elapsedAt: Long,
)

@Composable
internal fun rememberSpaceWeather(store: SpaceStore, id: String): SpaceWeatherUi {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val place by remember(store, id) { store.weatherPlace(id) }.collectAsStateWithLifecycle(null)
    val location = place
    var reading by remember(id, location) { mutableStateOf<SpaceWeatherReading?>(null) }
    var readFailed by remember(id) { mutableStateOf(false) }
    LaunchedEffect(store, id) {
        try {
            store.loadWeatherPlace(id)
        } catch (_: IOException) {
            readFailed = true
        }
    }
    LaunchedEffect(location, lifecycle) {
        if (location == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                val age = reading?.let { SystemClock.elapsedRealtime() - it.elapsedAt } ?: WEATHER_REFRESH_MS
                if (age >= WEATHER_REFRESH_MS) {
                    reading = SpaceWeatherReading(
                        LocalWeatherClient.forecast(location, dayOffset = 0),
                        System.currentTimeMillis(),
                        SystemClock.elapsedRealtime(),
                    )
                }
                val refreshAt = checkNotNull(reading).elapsedAt + WEATHER_REFRESH_MS
                delay((refreshAt - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
            }
        }
    }

    val current = reading
    val forecast = current?.forecast
    val state: String
    val status: String
    when {
        location == null && readFailed -> {
            state = "unavailable"
            status = stringResource(R.string.space_weather_settings_failed)
        }
        location == null -> {
            state = "unconfigured"
            status = stringResource(R.string.space_weather_select_place)
        }
        current == null -> {
            state = "loading"
            status = stringResource(R.string.space_weather_loading, location)
        }
        forecast == null -> {
            state = "unavailable"
            status = stringResource(R.string.space_weather_unavailable, location)
        }
        else -> {
            state = "ready"
            val time = DateFormat.getTimeFormat(context).format(Date(current.fetchedAt))
            status = stringResource(R.string.space_weather_checked, time)
        }
    }
    val details = buildList {
        if (forecast != null) {
            val date = forecast.date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
            add(stringResource(R.string.space_weather_place_date, forecast.place, date))
            forecast.conditions?.let { add(it) }
            forecast.highCelsius?.let { add(stringResource(R.string.space_weather_high, it)) }
            forecast.lowCelsius?.let { add(stringResource(R.string.space_weather_low, it)) }
            forecast.dailyPrecipitationPercent?.let { add(stringResource(R.string.space_weather_precipitation, it)) }
            forecast.maxPrecipitationPercent?.let { add(stringResource(R.string.space_weather_max_precipitation, it)) }
        }
    }
    val heading = stringResource(R.string.space_weather_heading)
    val message = remember(state, status, heading, details) {
        JSONObject()
            .put("type", "lami-space-weather")
            .put("state", state)
            .put("heading", heading)
            .put("status", status)
            .put("details", JSONArray(details))
            .toString()
    }
    return SpaceWeatherUi(place, forecast, message)
}

@Composable
internal fun SpaceWeatherSettings(store: SpaceStore, id: String, weather: SpaceWeatherUi, enabled: Boolean) {
    var open by rememberSaveable(id) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.testTag("space-weather-settings")) {
        Text(stringResource(R.string.space_weather_settings))
    }
    val uriHandler = LocalUriHandler.current
    weather.forecast?.let { forecast ->
        TextButton(onClick = { uriHandler.openUri(forecast.sourceUrl) }, modifier = Modifier.testTag("space-weather-source")) {
            Text(stringResource(R.string.space_weather_source, forecast.sourceLabel))
        }
    }
    if (!open) return

    val scope = rememberCoroutineScope()
    var input by rememberSaveable(id) { mutableStateOf(weather.place.orEmpty()) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val validPlace = input.validLocationLabel()
    fun save(place: String?) {
        saving = true
        failed = false
        scope.launch {
            try {
                store.setWeatherPlace(id, place)
                open = false
            } catch (_: IOException) {
                failed = true
            } finally {
                saving = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!saving) open = false },
        title = { Text(stringResource(R.string.space_weather_settings)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { if (it.length <= 100) input = it },
                    modifier = Modifier.fillMaxWidth().testTag("space-weather-place"),
                    label = { Text(stringResource(R.string.space_weather_place)) },
                    placeholder = { Text(stringResource(R.string.space_weather_place_example)) },
                    singleLine = true,
                    enabled = !saving,
                    isError = input.isNotBlank() && validPlace == null,
                )
                if (failed) {
                    Text(stringResource(R.string.space_weather_settings_failed), color = MaterialTheme.colorScheme.error)
                }
                if (weather.forecast?.sourceUrl == LOCAL_WEATHER_SOURCE) {
                    TextButton(
                        onClick = { uriHandler.openUri("https://creativecommons.org/licenses/by/4.0/") },
                        modifier = Modifier.padding(top = 2.dp),
                    ) { Text("Open-Meteo (CC BY 4.0)") }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { validPlace?.let(::save) },
                enabled = !saving && validPlace != null,
                modifier = Modifier.testTag("space-weather-save"),
            ) { Text(stringResource(R.string.space_weather_save)) }
        },
        dismissButton = {
            if (weather.place != null) {
                TextButton(onClick = { save(null) }, enabled = !saving) {
                    Text(stringResource(R.string.space_weather_clear))
                }
            }
            TextButton(onClick = { open = false }, enabled = !saving) { Text(stringResource(R.string.space_close)) }
        },
    )
}
