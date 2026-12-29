package io.github.ninbyo02.lami.tts

import android.media.AudioDeviceInfo
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.time.Duration
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.ShadowTextToSpeech

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [ControlledTextToSpeechShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class LiveConversationTtsPlayerTest {
    @Test fun `losing the selected output during synthesis does not fall back to the default`() {
        ShadowTextToSpeech.addVoice(Voice("offline-ja", Locale.JAPAN, 300, 200, false, emptySet()))
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(400, 0) }
        var output: AudioDeviceInfo? = AudioDeviceInfoBuilder.newBuilder()
            .setType(AudioDeviceInfo.TYPE_WIRED_HEADSET).build()
        val voice = LiveConversationTtsPlayer(RuntimeEnvironment.getApplication(), preferredOutput = { output })
        val engine = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()) as ControlledTextToSpeechShadow
        val main = shadowOf(Looper.getMainLooper())
        try {
            engine.onInitListener.onInit(TextToSpeech.SUCCESS)
            main.idle()
            voice.speak("最初の文です。次の文です。")
            val first = engine.fileRequests.single()

            output = null
            engine.utteranceProgressListener.onDone(first.id)
            main.idle()

            assertFalse(voice.isSpeaking.value)
            assertEquals(1, engine.fileRequests.size)
            assertFalse(first.file.exists())
        } finally {
            voice.shutdown()
        }
    }

    @Test fun `prefetched sentences keep the reply busy while the avatar rests`() {
        ShadowTextToSpeech.addVoice(Voice("offline-ja", Locale.JAPAN, 300, 200, false, emptySet()))
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(400, 0) }
        val voice = LiveConversationTtsPlayer(RuntimeEnvironment.getApplication(), preferredOutput = { null })
        val engine = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()) as ControlledTextToSpeechShadow
        val main = shadowOf(Looper.getMainLooper())
        val speaking = LiveVoicePlaybackState(LiveVoiceOutput.ANDROID_REPLY, LiveVoiceMouth.SMALL)
        val ready = LiveVoicePlaybackState(LiveVoiceOutput.ANDROID_REPLY, LiveVoiceMouth.CLOSED, isSentencePause = true)
        try {
            engine.onInitListener.onInit(TextToSpeech.SUCCESS)
            main.idle()
            voice.speak("最初の文です。次の文です。最後の文です。")

            val first = engine.fileRequests.single()
            assertEquals("最初の文です。", first.text)
            engine.utteranceProgressListener.onDone(first.id)
            main.idle()
            val next = engine.fileRequests[1]
            assertEquals("次の文です。", next.text)
            engine.utteranceProgressListener.onDone(next.id)
            main.idleFor(Duration.ofMillis(100))
            assertEquals(speaking, voice.playbackState.value)

            main.idleFor(Duration.ofMillis(300))
            assertEquals(ready, voice.playbackState.value)
            assertTrue(voice.isSpeaking.value)
            assertFalse(first.file.exists())
            assertEquals("最後の文です。", engine.fileRequests.last().text)

            main.idleFor(Duration.ofMillis(ANDROID_SENTENCE_POSE_MS + 10))
            assertEquals(speaking, voice.playbackState.value)
            voice.stop()
            engine.utteranceProgressListener.onDone(engine.fileRequests.last().id)
            main.idle()
            assertEquals(LiveVoicePlaybackState(), voice.playbackState.value)
            assertFalse(voice.isSpeaking.value)
            assertTrue(engine.fileRequests.none { it.file.exists() })
        } finally {
            voice.shutdown()
        }
    }
}
