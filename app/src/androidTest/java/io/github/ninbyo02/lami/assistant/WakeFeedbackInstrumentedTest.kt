package io.github.ninbyo02.lami.assistant

import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveConversationAudioRoute
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in physical test of the confirmed wake's feedback with a connected classic Bluetooth headset. */
class WakeFeedbackInstrumentedTest {
    @Test(timeout = 45_000)
    fun wakeReplyMatchesMediaVolumeAndRestoresCallVolume() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("wakeFeedbackAudit") == "true")
        val context = instrumentation.targetContext
        val audio = context.getSystemService(AudioManager::class.java)
        assumeTrue(audio.availableCommunicationDevices.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO })

        WakeWordStandby.acquireInteractiveCommunicationRoute().use {
            WakeWordStandby.acquireInteractiveMicrophone().use {
                val media = checkNotNull(readWakeReplyMediaVolume(audio))
                assumeTrue("An unmuted media volume is needed for this audit", media.level > 0 && !media.muted)
                val route = withContext(Dispatchers.Main.immediate) {
                    ChatLiveConversationAudioRoute.open(context, LiveConversationMicPreference.HEADSET)
                }
                try {
                    val status = withTimeout(8_000L) { route.status.first { it.canListen || it.error != null } }
                    assertTrue(status.canListen && status.bluetoothInputType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)

                    val stream = AudioManager.STREAM_VOICE_CALL
                    val original = audio.getStreamVolume(stream)
                    val minimum = audio.getStreamMinVolume(stream)
                    val maximum = audio.getStreamMaxVolume(stream)
                    val routeMedia = readWakeReplyMediaVolume(audio)
                    try {
                        assertTrue(requestWakeHaptic(context))
                        for (previous in listOf(minimum, maximum)) {
                            audio.setStreamVolume(stream, previous, 0)
                            delay(500)
                            assertEquals(previous, audio.getStreamVolume(stream))
                            val expected = wakeReplyScoVolumeTarget(previous, minimum, maximum, media.level, media.maximum)
                                ?: previous
                            val matchedVolume = AtomicBoolean(false)
                            val observer = launch(Dispatchers.IO) {
                                while (isActive) {
                                    if (audio.getStreamVolume(stream) == expected) matchedVolume.set(true)
                                    delay(25L)
                                }
                            }
                            try {
                                assertTrue(withContext(Dispatchers.IO) {
                                    playWakeAcknowledgement(context, headset = true, prepared = null,
                                        expectedBluetoothInputType = status.bluetoothInputType, mediaVolume = media)
                                })
                            } finally {
                                observer.cancelAndJoin()
                            }
                            assertTrue("SCO wake reply did not use media-equivalent volume $expected", matchedVolume.get())
                            assertEquals(previous, audio.getStreamVolume(stream))
                            assertEquals(routeMedia, readWakeReplyMediaVolume(audio))
                        }
                    } finally {
                        if (audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                            audio.setStreamVolume(stream, original, 0)
                        }
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main.immediate) { route.close() }
                }
            }
        }
    }
}
