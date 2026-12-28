package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Opt-in verification of live recording on an Android device without a connected headset. */
class LiveMicrophoneRouteInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    @Test fun withoutAHeadsetAutomaticCaptureUsesThePhoneMicrophone() = runBlocking {
        assumeTrue("Pass -e microphoneRouteAudit true to verify the physical microphone",
            InstrumentationRegistry.getArguments().getString("microphoneRouteAudit") == "true")
        val activity = compose.activity
        withContext(Dispatchers.Main.immediate) {
            val audio = activity.getSystemService(AudioManager::class.java)
            assumeTrue("Disconnect communication headsets before the test",
                selectLiveConversationOutput(audio.availableCommunicationDevices, audio.communicationDevice,
                    LiveConversationMicPreference.HEADSET) == null)
            assumeTrue("The device must be idle", audio.mode == AudioManager.MODE_NORMAL)
            activity.setShowWhenLocked(true)
            activity.setTurnScreenOn(true)

            ChatLiveConversationAudioRoute.open(activity, LiveConversationMicPreference.HEADSET).use { route ->
                val status = withTimeout(6_000L) { route.status.first { it.canListen || it.error != null } }
                assertFalse(status.canListen)
                assertNull(status.preferredCaptureDevice)
            }
            ChatLiveConversationAudioRoute.open(activity, LiveConversationMicPreference.AUTO).use { route ->
                val status = withTimeout(6_000L) { route.status.first { it.canListen || it.error != null } }
                assertTrue(status.error, status.canListen)
                val microphone = checkNotNull(status.preferredCaptureDevice)
                assertEquals(AudioDeviceInfo.TYPE_BUILTIN_MIC, microphone.type)

                var listening = false
                var delivered = false
                ChatLiveSpeechAudioSource.openLocal().use { source ->
                    withTimeout(6_000L) {
                        source.stream(
                            feedback = ChatLiveSpeechAudioFeedback(preferredCaptureDevice = microphone),
                            onPcm = { _, count ->
                                assertTrue(listening)
                                assertTrue(count > 0)
                                delivered = true
                                source.endInput()
                            },
                            onStarted = { listening = true },
                        )
                    }
                }
                assertTrue("The selected built-in microphone must deliver audio", delivered)
            }
        }
    }
}
