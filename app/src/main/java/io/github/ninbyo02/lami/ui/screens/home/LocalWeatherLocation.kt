package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.round
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal data class LocalWeatherLocation(
    val latitude: Double,
    val longitude: Double,
    val label: String,
    val prefecture: String? = null,
    val city: String? = null,
    val usedLastKnownLocation: Boolean = false,
)

internal fun hasWeatherLocationPermission(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

private const val FRESH_LOCATION_AGE_MS = 120_000L
private const val MAX_CACHED_LOCATION_AGE_MS = 900_000L
private const val CURRENT_LOCATION_TIMEOUT_MS = 6_000L
private const val WEATHER_ADDRESS_TIMEOUT_MS = 3_000L

@SuppressLint("MissingPermission") // The location permission is checked before any provider call.
internal suspend fun localWeatherLocation(context: Context): LocalWeatherLocation? {
    if (!hasWeatherLocationPermission(context)) return null
    val manager = context.getSystemService(LocationManager::class.java) ?: return null
    if (!manager.isLocationEnabled) return null
    val providers = listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
        .filter { manager.hasProvider(it) && manager.isProviderEnabled(it) }
    val cached = (providers + LocationManager.PASSIVE_PROVIDER)
        .filter(manager::hasProvider)
        .mapNotNull { availableWeatherLocation { manager.getLastKnownLocation(it) } }
        .filter { it.hasWeatherCoordinates() && it.elapsedRealtimeAgeMillis <= MAX_CACHED_LOCATION_AGE_MS }
        .maxByOrNull { it.elapsedRealtimeNanos }
    val current = cached?.takeIf { it.elapsedRealtimeAgeMillis <= FRESH_LOCATION_AGE_MS }
        ?: currentWeatherLocation(manager, providers, context.mainExecutor)
    val fix = current ?: cached ?: return null
    if (!hasWeatherLocationPermission(context)) return null
    val latitude = round(fix.latitude * 100) / 100
    val longitude = round(fix.longitude * 100) / 100
    val address = weatherAddress(context, latitude, longitude)
    val prefecture = address?.adminArea?.trim()?.takeIf { it.isNotEmpty() }
    val city = listOf(address?.locality, address?.subAdminArea).firstNotNullOfOrNull { name ->
        name?.trim()?.takeIf { it.isNotEmpty() && it != prefecture }
    }
    return LocalWeatherLocation(
        latitude = latitude,
        longitude = longitude,
        label = if (current == null) "直近の取得地点周辺" else "現在地周辺",
        prefecture = prefecture,
        city = city,
        usedLastKnownLocation = current == null,
    )
}

private suspend fun weatherAddress(context: Context, latitude: Double, longitude: Double): Address? {
    if (!Geocoder.isPresent()) return null
    return withTimeoutOrNull(WEATHER_ADDRESS_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            val listener = object : Geocoder.GeocodeListener {
                override fun onGeocode(addresses: List<Address>) {
                    val address = addresses.firstOrNull { it.countryCode?.equals("JP", ignoreCase = true) != false }
                    if (continuation.isActive) continuation.resume(address)
                }

                override fun onError(errorMessage: String?) {
                    if (continuation.isActive) continuation.resume(null)
                }
            }
            try {
                Geocoder(context, Locale.JAPAN).getFromLocation(latitude, longitude, 1, listener)
            } catch (_: IllegalArgumentException) {
                continuation.resume(null)
            } catch (_: SecurityException) {
                continuation.resume(null)
            }
        }
    }
}

private suspend fun currentWeatherLocation(
    manager: LocationManager,
    providers: List<String>,
    executor: Executor,
): Location? = withTimeoutOrNull(CURRENT_LOCATION_TIMEOUT_MS) {
    coroutineScope {
        val fixes = Channel<Location?>(providers.size)
        val requests = providers.map { provider ->
            launch { fixes.send(manager.awaitWeatherLocation(provider, executor)) }
        }
        try {
            repeat(providers.size) {
                val fix = fixes.receive()
                if (fix != null && fix.hasWeatherCoordinates()) return@coroutineScope fix
            }
            null
        } finally {
            requests.forEach { it.cancel() }
        }
    }
}

@SuppressLint("MissingPermission") // The caller checks permission; the provider may encounter revocation.
private suspend fun LocationManager.awaitWeatherLocation(provider: String, executor: Executor): Location? =
    suspendCancellableCoroutine { continuation ->
        val cancellation = CancellationSignal()
        continuation.invokeOnCancellation { cancellation.cancel() }
        try {
            getCurrentLocation(provider, cancellation, executor) { continuation.resume(it) }
        } catch (_: SecurityException) {
            continuation.resume(null)
        } catch (_: IllegalArgumentException) {
            continuation.resume(null)
        }
    }

private inline fun availableWeatherLocation(read: () -> Location?): Location? = try {
    read()
} catch (_: SecurityException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private fun Location.hasWeatherCoordinates(): Boolean = latitude in -90.0..90.0 && longitude in -180.0..180.0
