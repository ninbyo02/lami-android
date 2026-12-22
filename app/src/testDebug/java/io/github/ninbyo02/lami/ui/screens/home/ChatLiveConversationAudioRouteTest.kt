package io.github.ninbyo02.lami.ui.screens.home

import android.media.AudioDeviceInfo
import android.media.AudioManager
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import org.junit.Assert.assertEquals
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
    @Test fun headsetStandbySelectsScoWhileLeavingTheAudioModeNormal() {
        val context = RuntimeEnvironment.getApplication()
        val audio = context.getSystemService(AudioManager::class.java)
        val headset = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO).build()
        val port = ReflectionHelpers.getField<Any>(headset, "mPort")
        ReflectionHelpers.setField(port, "mRole", 2)
        shadowOf(audio).setAvailableCommunicationDevices(listOf(headset))

        ChatLiveConversationAudioRoute.open(context, LiveConversationMicPreference.HEADSET,
            manageCommunicationMode = false).use { route ->
            assertTrue(route.status.value.canListen)
            assertTrue(route.status.value.headset)
            assertEquals(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, route.status.value.bluetoothInputType)
            assertEquals(headset.id, audio.communicationDevice?.id)
            assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        }
        assertNull(audio.communicationDevice)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
    }
}
