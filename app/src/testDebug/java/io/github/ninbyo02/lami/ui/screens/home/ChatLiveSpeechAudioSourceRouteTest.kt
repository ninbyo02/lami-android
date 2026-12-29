package io.github.ninbyo02.lami.ui.screens.home

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import java.io.IOException
import java.time.Duration
import java.util.concurrent.Executor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatLiveSpeechAudioSourceRouteTest {
    private val selected = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 11, input = true)
    private val other = port(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 12, input = true)
    private val phone = port(AudioDeviceInfo.TYPE_BUILTIN_MIC, 13, input = true)
    private val feedback = ChatLiveSpeechAudioFeedback(preferredCaptureDevice = selected)

    @Test fun waitsForTheSelectedHeadsetMicrophoneBeforeAnnouncingListeningOrSendingSamples() {
        val headsetTypes = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET)
        for (type in headsetTypes) {
            val requestedMic = port(type, 11, input = true)
            val initialMic = port(type, 12, input = true)
            val recorder = TestRecorder(initialMic) { if (reads == 1) actual = requestedMic }
            val delivered = mutableListOf<Int>()
            ChatLiveSpeechAudioSource.openLocal(openRecorder = { recorder }).use { source ->
                runBlocking {
                    source.stream(ChatLiveSpeechAudioFeedback(preferredCaptureDevice = requestedMic),
                        onPcm = { bytes, _ ->
                            delivered.add(bytes[0].toInt())
                            source.endInput()
                        },
                    ) {
                        assertEquals(2, recorder.reads)
                        assertTrue(delivered.isEmpty())
                    }
                }
            }
            assertEquals(requestedMic.id, recorder.requested?.id)
            assertEquals(listOf(2), delivered)
            assertTrue(recorder.released)
        }
    }

    @Test fun preferenceAcceptedByAndroidIsInsufficientIfTheInputStaysOnAnotherMicrophone() {
        val recorder = TestRecorder(other) { ShadowSystemClock.advanceBy(Duration.ofSeconds(2)) }
        var started = false
        var delivered = false
        ChatLiveSpeechAudioSource.openLocal(openRecorder = { recorder }).use { source ->
            assertThrows(IOException::class.java) {
                runBlocking { source.stream(feedback, onPcm = { _, _ -> delivered = true }) { started = true } }
            }
        }
        assertEquals(selected.id, recorder.requested?.id)
        assertFalse(started)
        assertFalse(delivered)
        assertTrue(recorder.released)
    }

    @Test fun disconnectStopsCaptureBeforeAFrameFromTheFallbackMicrophoneIsDelivered() {
        val recorder = TestRecorder(selected) { if (reads == 2) actual = phone }
        val delivered = mutableListOf<Int>()
        ChatLiveSpeechAudioSource.openLocal(openRecorder = { recorder }).use { source ->
            assertThrows(IOException::class.java) {
                runBlocking { source.stream(feedback, onPcm = { bytes, _ -> delivered.add(bytes[0].toInt()) }) {} }
            }
        }
        assertEquals(listOf(1), delivered)
        assertFalse(recorder.recording)
        assertTrue(recorder.released)
    }

    @Test fun phonePreferenceKeepsTheActiveBuiltInMicrophoneWhenThePortDiffers() {
        val activePhone = port(AudioDeviceInfo.TYPE_BUILTIN_MIC, 14, input = true)
        val recorder = TestRecorder(activePhone) {}
        ChatLiveSpeechAudioSource.openLocal(openRecorder = { recorder }).use { source ->
            runBlocking {
                source.stream(ChatLiveSpeechAudioFeedback(preferredCaptureDevice = phone),
                    onPcm = { _, _ -> source.endInput() }) {}
            }
        }
        assertEquals(1, recorder.reads)
        assertNull(recorder.requested)
    }

    private class TestRecorder(
        var actual: AudioDeviceInfo,
        private val afterRead: TestRecorder.() -> Unit,
    ) : AudioRecord(MediaRecorder.AudioSource.MIC, 16_000, AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT, 32_000) {
        var requested: AudioDeviceInfo? = null
        var recording = false
        var released = false
        var reads = 0

        override fun getState(): Int = STATE_INITIALIZED
        override fun getRecordingState(): Int = if (recording) RECORDSTATE_RECORDING else RECORDSTATE_STOPPED
        override fun startRecording() { recording = true }
        override fun stop() { recording = false }
        override fun release() { released = true }
        override fun getRoutedDevice(): AudioDeviceInfo = actual
        override fun getActiveRecordingConfiguration(): AudioRecordingConfiguration? = null
        override fun registerAudioRecordingCallback(executor: Executor, callback: AudioManager.AudioRecordingCallback) {}
        override fun unregisterAudioRecordingCallback(callback: AudioManager.AudioRecordingCallback) {}

        override fun setPreferredDevice(deviceInfo: AudioDeviceInfo?): Boolean {
            requested = deviceInfo
            return true
        }

        override fun read(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, readMode: Int): Int {
            reads++
            check(reads <= 4) { "Capture requested more fake frames than the test provides" }
            audioData[offsetInShorts] = reads.toShort()
            afterRead()
            return 1
        }
    }
}
