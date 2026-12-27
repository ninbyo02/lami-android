package io.github.ninbyo02.lami.ui.screens.home

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class ChatLiveConversationAudioRouteTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val audio get() = context.getSystemService(AudioManager::class.java)
    private val speaker = port(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, 1)
    private val phoneMic = port(AudioDeviceInfo.TYPE_BUILTIN_MIC, 2, input = true)

    @Test fun headsetStandbySelectsScoWhileLeavingTheAudioModeNormal() {
        val headset = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 3)
        val microphone = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 4, input = true)
        devices(listOf(headset), listOf(microphone))

        ChatLiveConversationAudioRoute.open(context, LiveConversationMicPreference.HEADSET,
            manageCommunicationMode = false).use { route ->
            assertTrue(route.status.value.canListen)
            assertTrue(route.status.value.headset)
            assertEquals(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, route.status.value.bluetoothInputType)
            assertEquals(headset.id, audio.communicationDevice?.id)
            assertEquals(microphone.id, route.status.value.preferredCaptureDevice?.id)
            assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        }
        assertNull(audio.communicationDevice)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
    }

    @Test fun mediaOnlyBluetoothDoesNotEnableHeadsetRecordingAndAutoUsesPhoneMic() {
        devices(listOf(speaker, port(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 3)), listOf(phoneMic))
        open(LiveConversationMicPreference.HEADSET).use { route ->
            assertFalse(route.status.value.canListen)
            assertNull(route.status.value.preferredCaptureDevice)
        }
        open(LiveConversationMicPreference.AUTO).use { route ->
            assertTrue(route.status.value.canListen)
            assertFalse(route.status.value.headset)
            assertEquals(phoneMic.id, route.status.value.preferredCaptureDevice?.id)
        }
    }

    @Test fun multipleScoDevicesBindTheMicrophoneOfTheSelectedOutput() {
        val first = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 3, address = FIRST_HEADSET)
        val second = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 4, address = SECOND_HEADSET)
        val firstMic = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 5, input = true, address = FIRST_HEADSET)
        val secondMic = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 6, input = true, address = SECOND_HEADSET)
        devices(listOf(first, second), listOf(phoneMic, firstMic, secondMic))
        assertTrue(audio.setCommunicationDevice(second))

        open(LiveConversationMicPreference.HEADSET).use { route ->
            val status = route.status.value
            assertTrue(status.canListen)
            assertEquals(second.id, audio.communicationDevice?.id)
            assertEquals(secondMic.id, status.preferredCaptureDevice?.id)
            assertFalse(checkNotNull(status.preferredCaptureDevice).matchesLiveConversationInput(firstMic))
        }
    }

    @Test fun scoOutputWithoutAnIdentifiableInputStaysUnavailable() {
        val first = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 3, address = FIRST_HEADSET)
        val second = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 4, address = SECOND_HEADSET)
        val anonymousInput = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 5, input = true)
        devices(listOf(first, second), listOf(phoneMic, anonymousInput))

        open(LiveConversationMicPreference.HEADSET).use { route ->
            assertEquals(first.id, audio.communicationDevice?.id)
            assertFalse(route.status.value.canListen)
            assertNull(route.status.value.preferredCaptureDevice)
        }
    }

    @Test fun bleAndWiredHeadsetsRequireTheirOwnInput() {
        for (type in listOf(AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET)) {
            val output = port(type, 3)
            val input = port(type, 4, input = true)
            devices(listOf(speaker, output), listOf(phoneMic))

            open(LiveConversationMicPreference.HEADSET).use { route ->
                assertFalse(route.status.value.canListen)
                devices(listOf(speaker, output), listOf(phoneMic, input))
                assertTrue(route.status.value.canListen)
                assertEquals(input.id, route.status.value.preferredCaptureDevice?.id)
                assertEquals(type, route.status.value.preferredCaptureDevice?.type)
            }
        }
    }

    @Test fun activeCallBlocksRecordingAndNormalModeRestoresIt() {
        devices(listOf(speaker), listOf(phoneMic))
        audio.mode = AudioManager.MODE_IN_CALL

        open(LiveConversationMicPreference.AUTO).use { route ->
            assertFalse(route.status.value.canListen)
            assertEquals(AudioManager.MODE_IN_CALL, audio.mode)

            audio.mode = AudioManager.MODE_NORMAL
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(route.status.value.canListen)
            assertEquals(phoneMic.id, route.status.value.preferredCaptureDevice?.id)

            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(route.status.value.canListen)
            assertNull(route.status.value.preferredCaptureDevice)
        }
    }

    @Test fun automaticModeSwitchesToThePhoneMicOnDisconnectAndBackOnReconnect() {
        val output = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 3)
        val input = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 4, input = true)
        devices(listOf(speaker, output), listOf(phoneMic, input))

        open(LiveConversationMicPreference.AUTO).use { route ->
            assertEquals(input.id, route.status.value.preferredCaptureDevice?.id)
            devices(listOf(speaker), listOf(phoneMic))
            assertTrue(route.status.value.canListen)
            assertFalse(route.status.value.headset)
            assertEquals(phoneMic.id, route.status.value.preferredCaptureDevice?.id)
            devices(listOf(speaker, output), listOf(phoneMic, input))
            assertEquals(input.id, route.status.value.preferredCaptureDevice?.id)
        }
    }

    @Test fun disconnectStopsHeadsetOnlyRecording() {
        val output = port(AudioDeviceInfo.TYPE_WIRED_HEADSET, 3)
        val input = port(AudioDeviceInfo.TYPE_WIRED_HEADSET, 4, input = true)
        devices(listOf(speaker, output), listOf(phoneMic, input))

        open(LiveConversationMicPreference.HEADSET).use { route ->
            assertTrue(route.status.value.canListen)
            devices(listOf(speaker), listOf(phoneMic))
            assertFalse(route.status.value.canListen)
            assertNull(route.status.value.preferredCaptureDevice)
        }
    }

    private fun open(preference: LiveConversationMicPreference) =
        ChatLiveConversationAudioRoute.open(context, preference, manageCommunicationMode = false)

    private fun devices(outputs: List<AudioDeviceInfo>, inputs: List<AudioDeviceInfo>) {
        val manager = shadowOf(audio)
        val previousInputs = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        manager.setAvailableCommunicationDevices(outputs)
        manager.setOutputDevices(outputs)
        (previousInputs - inputs.toSet()).forEach { manager.removeInputDevice(it, true) }
        (inputs - previousInputs.toSet()).forEach { manager.addInputDevice(it, true) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private companion object {
        const val FIRST_HEADSET = "A0:00:00:00:00:01"
        const val SECOND_HEADSET = "A0:00:00:00:00:02"
    }
}

internal fun port(type: Int, id: Int, input: Boolean = false, address: String = ""): AudioDeviceInfo {
    val device = AudioDeviceInfoBuilder.newBuilder().setType(type).build()
    val port = ReflectionHelpers.getField<Any>(device, "mPort")
    val handle = ReflectionHelpers.getField<Any>(port, "mHandle")
    ReflectionHelpers.setField(handle, "mId", id)
    ReflectionHelpers.setField(port, "mRole", if (input) 1 else 2)
    if (input) {
        // The shadow's builder uses Android's output mapping, which has no built-in microphone type.
        val internalType = ReflectionHelpers.callStaticMethod<Int>(AudioDeviceInfo::class.java,
            "convertDeviceTypeToInternalInputDevice", ReflectionHelpers.ClassParameter.from(Int::class.java, type))
        ReflectionHelpers.setField(port, "mType", internalType)
    }
    ReflectionHelpers.setField(port, "mAddress", address)
    check(device.type == type)
    return device
}
