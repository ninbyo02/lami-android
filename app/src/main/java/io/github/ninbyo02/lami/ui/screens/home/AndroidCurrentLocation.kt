package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.location.LocationRequest
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun hasPreciseLocationPermission(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

internal fun hasCurrentLocationPermission(context: Context): Boolean = hasPreciseLocationPermission(context) ||
    context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

@Composable
internal fun CurrentLocationDisplay() {
    val view = LocalView.current
    DisposableEffect(view) {
        val previous = view.keepScreenOn
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }
}

@Composable
internal fun CurrentLocationMapAction(coordinates: String) {
    val context = LocalContext.current
    Column {
        Text(
            "開くと、この地点の座標をGoogle マップに渡します。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = {
            val uri = Uri.parse("https://www.google.com/maps/search/").buildUpon()
                .appendQueryParameter("api", "1")
                .appendQueryParameter("query", coordinates)
                .build()
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(context, "Google マップを開けるアプリが見つかりませんでした。", Toast.LENGTH_SHORT).show()
            }
        }) {
            Text("Google マップで開く")
        }
    }
}

@SuppressLint("MissingPermission")
internal suspend fun readAndroidCurrentLocation(context: Context, gpsOnly: Boolean = false,
    timeoutMillis: Long = if (gpsOnly) 40_000 else 12_000): CurrentLocationReply = withContext(Dispatchers.IO) {
    require(timeoutMillis in 1..40_000)
    fun denied() = CurrentLocationReply("現在地を取得するには、LAMIに位置情報の利用を許可してください。正確な場所を調べる場合は、Androidのアプリ権限で「正確な位置情報」をオンにしてください。", false, LOCATION_PERMISSION_NEEDED)
    if (!hasCurrentLocationPermission(context)) return@withContext denied()
    if (gpsOnly && !hasPreciseLocationPermission(context)) return@withContext CurrentLocationReply(
        "GPSで測位するには、Androidのアプリ権限でLAMIの「正確な位置情報」を許可してください。", false, LOCATION_PERMISSION_NEEDED)
    val manager = context.getSystemService(LocationManager::class.java)
        ?: return@withContext CurrentLocationReply("この端末では位置情報を取得できませんでした。", false)
    if (!manager.isLocationEnabled) return@withContext CurrentLocationReply("Androidの位置情報がオフになっています。端末の位置情報をオンにして、もう一度お尋ねください。", false, LOCATION_DISABLED)
    val precise = hasPreciseLocationPermission(context)
    val providers = (if (gpsOnly) listOf(LocationManager.GPS_PROVIDER)
        else if (precise) listOf(LocationManager.GPS_PROVIDER, LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER)
        else listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER))
        .filter { runCatching { manager.hasProvider(it) && manager.isProviderEnabled(it) }.getOrDefault(false) }
    var best: CurrentLocationFix? = null
    val current = withTimeoutOrNull(timeoutMillis) {
        coroutineScope {
            val channel = Channel<CurrentLocationFix?>(providers.size.coerceAtLeast(1))
            val jobs = providers.map { provider -> launch {
                channel.send(manager.currentFix(context, provider, timeoutMillis)?.toCurrentFix(!precise))
            } }
            try {
                repeat(providers.size) {
                    val fix = channel.receive()?.takeIf { acceptsCurrentLocationFix(it, gpsOnly) } ?: return@repeat
                    if (best == null || (fix.accuracyMeters ?: Float.MAX_VALUE) < (best?.accuracyMeters ?: Float.MAX_VALUE)) best = fix
                    if (!precise || fix.accuracyMeters?.let { it <= 50 } == true) return@coroutineScope fix
                }
                best
            } finally { jobs.forEach { it.cancel() } }
        }
    } ?: best
    if (!hasCurrentLocationPermission(context)) return@withContext denied()
    // An old cached fix is never silently described as the current position.
    val cacheProviders = if (gpsOnly) providers else providers + LocationManager.PASSIVE_PROVIDER
    val fix = current ?: cacheProviders.mapNotNull { provider ->
        runCatching { manager.getLastKnownLocation(provider)?.toCurrentFix(!precise, cached = true) }.getOrNull()
            ?.takeIf { acceptsCurrentLocationFix(it, gpsOnly) }
    }.maxByOrNull { it.capturedAtMs }
    if (fix == null) return@withContext CurrentLocationReply(if (gpsOnly)
        "GPSの位置情報を時間内に取得できませんでした。空が見える場所で、LAMIの画面を開いたままもう一度お尋ねください。通常の「今どこ？」ではWi-Fi・基地局なども使って現在地を調べられます。"
        else "現在地を取得できませんでした。屋内などではGPSが届きにくいことがあります。位置情報の設定を確認し、少し待ってもう一度お尋ねください。", false)
    val address = currentLocationAddress(context, fix)
    if (!hasCurrentLocationPermission(context)) return@withContext denied()
    if (precise && !hasPreciseLocationPermission(context)) return@withContext denied()
    currentLocationReply(fix.copy(ageMs = fix.elapsedRealtimeMs?.let { SystemClock.elapsedRealtime() - it } ?: fix.ageMs), address)
}

private fun Location.toCurrentFix(approximate: Boolean, cached: Boolean = false): CurrentLocationFix {
    val age = (SystemClock.elapsedRealtimeNanos() - elapsedRealtimeNanos) / 1_000_000
    return CurrentLocationFix(latitude, longitude, if (hasAccuracy()) accuracy else null, time, age, provider.orEmpty(), approximate, cached,
        elapsedRealtimeNanos / 1_000_000)
}

@SuppressLint("MissingPermission")
private suspend fun LocationManager.currentFix(context: Context, provider: String, timeoutMillis: Long): Location? = suspendCancellableCoroutine { cont ->
    val cancellation = CancellationSignal()
    val completed = AtomicBoolean()
    fun finish(location: Location?) { if (completed.compareAndSet(false, true) && cont.isActive) cont.resume(location) }
    cont.invokeOnCancellation { completed.set(true); cancellation.cancel() }
    try {
        val request = LocationRequest.Builder(1_000).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
            .setDurationMillis(timeoutMillis).setMaxUpdates(1).build()
        getCurrentLocation(provider, request, cancellation, context.mainExecutor, ::finish)
    } catch (_: SecurityException) { finish(null) }
    catch (_: android.os.OperationCanceledException) { finish(null) }
    catch (_: IllegalArgumentException) { finish(null) }
    catch (_: IllegalStateException) { finish(null) }
}

private suspend fun currentLocationAddress(context: Context, fix: CurrentLocationFix): String? {
    if (!Geocoder.isPresent()) return null
    return withTimeoutOrNull(3_000) {
        suspendCancellableCoroutine { cont ->
            val completed = AtomicBoolean()
            fun finish(address: Address?) {
                if (completed.compareAndSet(false, true) && cont.isActive) {
                    val names = listOfNotNull(address?.countryName?.takeUnless { address?.countryCode == "JP" },
                        address?.adminArea, address?.locality ?: address?.subAdminArea,
                        address?.subLocality?.takeUnless { fix.approximate || (fix.accuracyMeters ?: Float.MAX_VALUE) > 500 },
                        address?.thoroughfare?.takeUnless { fix.approximate || (fix.accuracyMeters ?: Float.MAX_VALUE) > 100 })
                    cont.resume(names.map(String::trim).filter(String::isNotEmpty).distinct().joinToString("").takeIf(String::isNotEmpty))
                }
            }
            cont.invokeOnCancellation { completed.set(true) }
            try {
                Geocoder(context, Locale.JAPAN).getFromLocation(fix.latitude, fix.longitude, 1, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: List<Address>) = finish(addresses.firstOrNull())
                    override fun onError(errorMessage: String?) = finish(null)
                })
            } catch (_: Exception) { finish(null) }
        }
    }
}
