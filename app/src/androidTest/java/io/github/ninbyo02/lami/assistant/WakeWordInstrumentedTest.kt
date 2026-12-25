package io.github.ninbyo02.lami.assistant

import android.content.ComponentName
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.asr.recognizeWakeCommand
import io.github.ninbyo02.lami.asr.foundation.wake.DEFAULT_WAKE_WORD
import io.github.ninbyo02.lami.asr.foundation.wake.JapaneseWakeWord
import io.github.ninbyo02.lami.asr.platform.sherpa.BundledReazonSpeech
import io.github.ninbyo02.lami.asr.platform.sherpa.JapaneseKeywordSpotter
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechResult
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in tests use known, synthetic 16 kHz PCM files staged in the app's diagnostics directory. */
class WakeWordInstrumentedTest {
    @Test(timeout = 90_000)
    fun bundledModelsRecognizeArbitraryJapanesePhrases() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("wakeWordPcmAudit") == "true")
        val context = instrumentation.targetContext
        val root = context.filesDir.resolve("diagnostics/wake-word")
        val cases = listOf(DEFAULT_WAKE_WORD to "lami.pcm", "おはよう博士" to "other.pcm")
        withContext(Dispatchers.IO) {
            for ((phrase, name) in cases) {
                val keyword = JapaneseWakeWord.compile(phrase)
                val pcm = floats(root.resolve(name).readBytes())
                try {
                    JapaneseKeywordSpotter(context, keyword).use { spotter ->
                        fun detect(batched: Boolean): Pair<Int, Int?>? {
                            spotter.reset()
                            val frame = FloatArray(320)
                            try {
                                // Include the same encoder look-ahead for both input paths.
                                for (start in 0 until pcm.size + 12_800 step frame.size) {
                                    frame.fill(0f)
                                    if (start < pcm.size) {
                                        pcm.copyInto(frame, startIndex = start, endIndex = minOf(start + frame.size, pcm.size))
                                    }
                                    val hit = if (batched) spotter.acceptStandbyFrame(frame) else spotter.accept(frame)
                                    if (hit != null) return (start + frame.size) to hit.phoneDurationSamples
                                }
                                return null
                            } finally {
                                frame.fill(0f)
                            }
                        }
                        val baseline = detect(batched = false)
                        assertNotNull("KWS did not detect $phrase", baseline)
                        assertEquals("Standby batching changed the native detection boundary for $phrase", baseline, detect(batched = true))
                    }
                    BundledReazonSpeech(context, verification = true).use { recognizer ->
                        val text = recognizer.recognize(pcm)
                        assertNotNull("Independent ASR did not confirm $phrase: $text", keyword.confirm(text))
                    }
                } finally {
                    pcm.fill(0f)
                }
            }
        }
    }

    @Test(timeout = 120_000)
    fun screenOffMicrophoneWakeOpensExistingAssistant() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("wakeWordDeviceAudit") == "true")
        val context = instrumentation.targetContext
        val preferences = SettingsPreferences(context)
        val previous = preferences.wakeWordConfigurationFlow.first()
        val audio = context.getSystemService(AudioManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        val oldVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val wasInteractive = power.isInteractive
        val phrase = arguments.getString("wakeWordDevicePhrase") ?: DEFAULT_WAKE_WORD
        val fixture = arguments.getString("wakeWordDeviceFixture") ?: "lami.pcm"
        val expectedCommand = arguments.getString("wakeWordDeviceCommand")
        val offline = arguments.getString("wakeWordDeviceOffline") == "true"
        val source = context.filesDir.resolve("diagnostics/wake-word/$fixture").readBytes()
        fun key(code: Int) = shell("input keyevent $code")
        try {
            assertTrue("LAMI's VoiceInteractionService must be selected", LamiVoiceInteractionService.isSelected(context))
            // Starting instrumentation force-stops the original process. Refresh the system
            // binding so this opt-in audit exercises the actual assistant in the test process.
            val component = ComponentName(context, LamiVoiceInteractionService::class.java).flattenToShortString()
            try {
                shell("settings put secure voice_interaction_service \"\"")
                withTimeout(5_000) {
                    while (shell("dumpsys voiceinteraction").contains("mComponent=$component")) delay(100)
                }
            } finally {
                shell("settings put secure voice_interaction_service $component")
            }
            preferences.setWakeWordConfiguration(phrase, "", true)
            key(223) // KEYCODE_SLEEP
            withTimeout(30_000) { while (power.isInteractive) delay(100) }
            assumeTrue("Screen-off invocation requires a device without an active keyguard", isAssistantInputUnlocked(context))
            withTimeout(30_000) { WakeWordStandby.status.first { it == WakeWordStandbyStatus.LISTENING } }
            val baseline = IntegratedAssistantRequests.state.value.latestId
            if (offline) {
                assertEquals("Wi-Fi must be off", "0", shell("settings get global wifi_on").trim())
                assertEquals(WakeWordBackend.CPU, WakeWordStandby.backend.value.backend)
                assertTrue("The CPU fallback must use the handset microphone",
                    WakeWordStandby.backend.value.fallback && !WakeWordStandby.backend.value.headset)
                delay(7_000)
                assertEquals("Quiet standby woke the assistant", baseline, IntegratedAssistantRequests.state.value.latestId)
                assertTrue("Screen must be off when playback starts", !power.isInteractive)
            }
            val invocation = async {
                val state = withTimeout(35_000) {
                    IntegratedAssistantRequests.state.first { it.latestId > baseline && it.isBusy }
                }
                IntegratedAssistantRequests.cancel(state.latestId)
                checkNotNull(state.active ?: state.pending) to SystemClock.elapsedRealtime()
            }
            audio.setStreamVolume(AudioManager.STREAM_MUSIC,
                maxOf(oldVolume, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 2), 0)
            val playbackStarted = SystemClock.elapsedRealtime()
            playPcm(audio, source)
            val (request, invokedAt) = invocation.await()
            assertTrue(request.fromWakeWord)
            assertTrue(request.autoSubmit)
            if (expectedCommand == null) {
                assertEquals(null, request.recognizedCommand)
            } else {
                val expectedReading = checkNotNull(JapaneseWakeWord.suggestReading(expectedCommand))
                assertEquals(expectedReading, request.recognizedCommand?.let { JapaneseWakeWord.suggestReading(it) })
            }
            withTimeout(10_000) { while (!power.isInteractive) delay(100) }
            withTimeout(30_000) { WakeWordStandby.status.first { it == WakeWordStandbyStatus.LISTENING } }
            if (offline) {
                assertEquals("Wi-Fi must stay off", "0", shell("settings get global wifi_on").trim())
                assertEquals(WakeWordBackend.CPU, WakeWordStandby.backend.value.backend)
            }
            instrumentation.sendStatus(0, Bundle().apply {
                putString("wake_word_screen_off", "real microphone, Activity handoff and standby rearm passed")
                putLong("wake_word_playback_to_invocation_ms", invokedAt - playbackStarted)
            })
        } finally {
            withContext(NonCancellable) {
                IntegratedAssistantRequests.cancelLatest()
                preferences.setWakeWordConfiguration(previous.phrase, previous.reading, previous.enabled)
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, oldVolume, 0)
                key(if (wasInteractive) 224 else 223)
                source.fill(0)
            }
        }
    }

    @Test(timeout = 90_000)
    fun postWakeCommandUsesBundledRecognition() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("wakeWordCommandAudit") == "true")
        val context = instrumentation.targetContext
        val audio = context.getSystemService(AudioManager::class.java)
        val oldVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val source = context.filesDir.resolve("diagnostics/wake-word/utterance.pcm").readBytes()
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                val ready = CompletableDeferred<Unit>()
                val result = async(Dispatchers.IO) {
                    recognizeWakeCommand(context, false, { ready.complete(Unit) }, {}, {})
                }
                try {
                    withTimeout(20_000) { ready.await() }
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC,
                        maxOf(oldVolume, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 2), 0)
                    playPcm(audio, source)
                    val speech = withTimeout(25_000) { result.await() }
                    val text = (speech as? ChatLiveSpeechResult.Recognized)?.text?.trimEnd('。', '？', '?')
                    val expected = setOf("明日の天気を教えて", "あすの天気を教えて", "あしたの天気を教えて")
                    assertTrue("Unexpected command transcript: $text", text in expected)
                } finally {
                    result.cancel()
                }
            }
        } finally {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, oldVolume, 0)
            source.fill(0)
        }
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command),
    ).bufferedReader().use { it.readText() }

    private suspend fun playPcm(audio: AudioManager, source: ByteArray) = withContext(Dispatchers.IO) {
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(16_000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(source.size).build()
        try {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let(track::setPreferredDevice)
            assertTrue(track.write(source, 0, source.size) == source.size)
            track.play()
            delay(source.size / 32L + 300L)
        } finally {
            track.release()
        }
    }

    private fun floats(bytes: ByteArray): FloatArray {
        val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(samples.remaining()) { samples.get() / 32768f }
    }
}
