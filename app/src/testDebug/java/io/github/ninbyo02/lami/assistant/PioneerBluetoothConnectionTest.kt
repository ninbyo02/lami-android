package io.github.ninbyo02.lami.assistant

import android.Manifest
import android.bluetooth.BluetoothManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PioneerBluetoothConnectionTest {
    private val application get() = RuntimeEnvironment.getApplication()
    private val adapter get() = application.getSystemService(BluetoothManager::class.java).adapter
    private val audio get() = application.getSystemService(AudioManager::class.java)

    @Test
    fun pairedHeadsetRemainsPairedWhenItsAudioProfilesDisconnect() {
        pairPioneer()
        val media = audioDevice(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, PIONEER, "SE-MS7BT")
        val sco = audioDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, PIONEER, "Phone")
        shadowOf(audio).setOutputDevices(listOf(media, sco))
        shadowOf(audio).setAvailableCommunicationDevices(listOf(sco))

        val connected = PioneerBluetoothConnection.read(application)
        assertEquals(PioneerPairingState.PAIRED, connected.pairing)
        assertTrue(connected.mediaConnected)
        assertTrue(connected.microphoneConnected)

        shadowOf(audio).setOutputDevices(emptyList())
        shadowOf(audio).setAvailableCommunicationDevices(emptyList())
        val disconnected = PioneerBluetoothConnection.read(application)
        assertEquals(PioneerPairingState.PAIRED, disconnected.pairing)
        assertFalse(disconnected.mediaConnected)
        assertFalse(disconnected.microphoneConnected)
        assertEquals("接続設定", disconnected.settingsAction)
    }

    @Test
    fun mediaOnlyPairingDoesNotClaimHeadsetMicrophoneIsConnected() {
        pairPioneer()
        shadowOf(audio).setOutputDevices(listOf(audioDevice(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, PIONEER, "SE-MS7BT")))
        shadowOf(audio).setAvailableCommunicationDevices(listOf(audioDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, OTHER, "Other")))

        val status = PioneerBluetoothConnection.read(application)
        assertEquals(PioneerPairingState.PAIRED, status.pairing)
        assertTrue(status.mediaConnected)
        assertFalse(status.microphoneConnected)
    }

    @Test
    fun missingPermissionAndDisabledBluetoothAreNotReportedAsUnpaired() {
        shadowOf(application).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        assertEquals(PioneerPairingState.PERMISSION_REQUIRED, PioneerBluetoothConnection.read(application).pairing)
        shadowOf(application).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(adapter).setEnabled(false)
        assertEquals(PioneerPairingState.BLUETOOTH_OFF, PioneerBluetoothConnection.read(application).pairing)
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(emptySet())
        assertEquals(PioneerPairingState.UNPAIRED, PioneerBluetoothConnection.read(application).pairing)
    }

    @Test
    fun audioPortSelectionUsesThePairedDeviceAndRejectsAmbiguousRoutes() {
        val pioneer = audioDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, PIONEER, "Phone")
        val other = audioDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, OTHER, "Other")
        val anonymous = audioDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "00:00:00:00:00:00", "Phone")
        assertSame(pioneer, PioneerBluetoothConnection.selectScoDevice(listOf(other, pioneer), PIONEER, true))
        assertSame(anonymous, PioneerBluetoothConnection.selectScoDevice(listOf(anonymous), PIONEER, true))
        assertNull(PioneerBluetoothConnection.selectScoDevice(listOf(other), PIONEER, true))
        assertNull(PioneerBluetoothConnection.selectScoDevice(listOf(other, anonymous), PIONEER, true))
    }

    private fun pairPioneer() {
        shadowOf(application).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(adapter).setEnabled(true)
        val device = adapter.getRemoteDevice(PIONEER)
        shadowOf(device).setName("SE-MS7BT")
        shadowOf(adapter).setBondedDevices(setOf(device))
    }

    private fun audioDevice(type: Int, address: String, name: String): AudioDeviceInfo {
        val device = AudioDeviceInfoBuilder.newBuilder().setType(type).build()
        val port = ReflectionHelpers.getField<Any>(device, "mPort")
        ReflectionHelpers.setField(port, "mName", name)
        ReflectionHelpers.setField(port, "mAddress", address)
        ReflectionHelpers.setField(port, "mRole", 2)
        return device
    }

    private companion object {
        const val PIONEER = "A0:00:00:00:00:01"
        const val OTHER = "A0:00:00:00:00:02"
    }
}
