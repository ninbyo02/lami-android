package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.content.Context
import android.location.LocationManager
import android.location.Location
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class CurrentLocationPermissionTest {
    @Test fun missingPermissionReturnsHelpWithoutInventingCoordinates() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        assertFalse(hasCurrentLocationPermission(app))
        val reply = readAndroidCurrentLocation(app)
        assertFalse(reply.success); assertEquals(LOCATION_PERMISSION_NEEDED, reply.status)
        assertFalse(reply.message.contains("緯度")); assertFalse(reply.message.contains("Nature Remo"))
    }

    @Test fun locationDisabledReturnsTheSpecificSettingActionEvenWhenPermissionIsGranted() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        shadowOf(manager).setLocationEnabled(false)
        assertTrue(hasPreciseLocationPermission(app))
        val reply = readAndroidCurrentLocation(app)
        assertFalse(reply.success); assertEquals(LOCATION_DISABLED, reply.status)
        assertFalse(reply.message.contains("緯度"))
    }

    @Test fun satelliteTimeoutCannotFallBackToAnAvailableNetworkOrPassiveFix() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val shadow = shadowOf(manager)
        shadow.setLocationEnabled(true); shadow.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        val network = Location(LocationManager.NETWORK_PROVIDER).apply {
            latitude = 1.0; longitude = 2.0; accuracy = 13f; time = System.currentTimeMillis(); elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        shadow.setLastKnownLocation(LocationManager.NETWORK_PROVIDER, network)
        shadow.setLastKnownLocation(LocationManager.PASSIVE_PROVIDER, network)
        val reply = readAndroidCurrentLocation(app, gpsOnly = true, timeoutMillis = 25)
        assertFalse(reply.success); assertTrue(reply.message.contains("GPS")); assertFalse(reply.message.contains("緯度："))
    }
}
