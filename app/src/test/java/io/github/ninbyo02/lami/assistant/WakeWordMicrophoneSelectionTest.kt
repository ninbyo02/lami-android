package io.github.ninbyo02.lami.assistant

import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import org.junit.Assert.assertEquals
import org.junit.Test

class WakeWordMicrophoneSelectionTest {
    @Test fun automaticFollowsConnectedHeadsetAndReturnsToPhoneWhenDisconnected() {
        assertEquals(WakeWordMicrophoneSelection(31),
            selectWakeWordMicrophone(LiveConversationMicPreference.AUTO, 31))
        assertEquals(WakeWordMicrophoneSelection(),
            selectWakeWordMicrophone(LiveConversationMicPreference.AUTO, null))
    }

    @Test fun explicitHeadsetWaitsForTheDeviceRatherThanListeningOnThePhone() {
        assertEquals(WakeWordMicrophoneSelection(awaitingHeadset = true),
            selectWakeWordMicrophone(LiveConversationMicPreference.HEADSET, null))
        assertEquals(WakeWordMicrophoneSelection(31),
            selectWakeWordMicrophone(LiveConversationMicPreference.HEADSET, 31))
    }

    @Test fun phonePreferenceDoesNotSwitchToAHeadset() {
        assertEquals(WakeWordMicrophoneSelection(),
            selectWakeWordMicrophone(LiveConversationMicPreference.PHONE, 31))
    }

    @Test fun mediaButtonStandbyKeepsScoFreeWithoutChangingTheSavedMicrophonePreference() {
        for (preference in LiveConversationMicPreference.entries) {
            assertEquals(WakeWordMicrophoneSelection(),
                selectWakeWordMicrophone(preference, 31, bluetoothButtonStandby = true))
            assertEquals(selectWakeWordMicrophone(preference, 31),
                selectWakeWordMicrophone(preference, 31, bluetoothButtonStandby = false))
        }
    }
}
