package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Opt-in real CameraX and on-device ASR. Frames/audio stay in memory; no model, chat or IR writes. */
class LiveCameraHardwareInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)

    @Test fun recognizerClosingItsPipeEndsMicrophoneCaptureCleanly() = runBlocking {
        assumeTrue("Pass -e cameraHardware true on a connected phone",
            InstrumentationRegistry.getArguments().getString("cameraHardware") == "true")
        compose.activity.runOnUiThread { compose.activity.setShowWhenLocked(true); compose.activity.setTurnScreenOn(true) }
        ChatLiveSpeechAudioSource.open().use { input ->
            withTimeout(5_000L) { input.stream(onStarted = { input.descriptor.close() }) }
        }
    }

    @Test fun manualSwitchesKeepRealCameraAndRecognitionUsableWithoutStatusSpeech() {
        assumeTrue("Pass -e cameraHardware true on a connected phone",
            InstrumentationRegistry.getArguments().getString("cameraHardware") == "true")
        val camera = LiveConversationCamera()
        val starts = AtomicInteger(); val listening = AtomicInteger(); val active = AtomicInteger()
        val maximumActive = AtomicInteger(); val failures = AtomicInteger(); val notices = AtomicInteger()
        val context = compose.activity
        val recognition = ChatLiveSpeechRecognition { callbacks ->
            starts.incrementAndGet()
            maximumActive.accumulateAndGet(active.incrementAndGet(), ::maxOf)
            try {
                ChatLiveSpeechRecognizer.recognize(context,
                    onListening = { listening.incrementAndGet(); callbacks.onListening() },
                    onSpeechStart = callbacks.onSpeechStart, onSpeechEnd = callbacks.onSpeechEnd,
                    onPartialTranscript = callbacks.onPartialTranscript, audioFeedback = callbacks.audioFeedback,
                ).also { if (it is ChatLiveSpeechResult.Failed || it == ChatLiveSpeechResult.Unavailable) failures.incrementAndGet() }
            } finally { active.decrementAndGet() }
        }
        val voice = object : LiveConversationSpeech {
            override val isSpeaking = MutableStateFlow(false)
            override val offlineVoiceAvailable = MutableStateFlow<Boolean?>(true)
            override fun speak(text: String) { notices.incrementAndGet() }
            override suspend fun prepareAnnouncement(text: String): FloatArray? {
                if (text in listOf("オンです。", "オフです。", "オンにしますか？", "使えません。")) notices.incrementAndGet()
                return null
            }
            override suspend fun playBackchannel(samples: FloatArray) = Unit
            override fun stop() = Unit
            override fun shutdown() = Unit
        }
        var enabled by mutableStateOf(true)
        var speaking by mutableStateOf(false)
        var answer by mutableStateOf<String?>(null)
        var questions = 0
        compose.activity.runOnUiThread { context.setShowWhenLocked(true); context.setTurnScreenOn(true) }
        compose.setContent {
            MaterialTheme {
                ChatLiveCameraDialog(onDismiss = { enabled = false }, onFramesSelected = {}, maxFrames = 1,
                    conversation = ChatLiveConversationConfig(enabled, speaking,
                        io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference.AUTO,
                        onQuestion = { _, _, _ -> questions++; answer = "試験応答 $questions"; true },
                        answer = answer, speaking = speaking, camera = camera, backchannelVoice = voice),
                    recognition = recognition)
            }
        }
        val began = SystemClock.elapsedRealtime()
        try {
            compose.waitUntil(20_000) { listening.get() > 0 || failures.get() > 0 }
            assertTrue("The real microphone and on-device recognizer must become ready", listening.get() > 0)
            repeat(5) {
                compose.onNodeWithTag("live-camera-toggle").performClick()
                compose.waitUntil(12_000) { camera.ready || camera.error != null }
                compose.runOnIdle { assertTrue("CameraX must supply a new frame", camera.ready); speaking = true }
                compose.runOnIdle { speaking = false }
                compose.onNodeWithTag("live-camera-toggle").performClick()
                compose.runOnIdle { assertFalse(camera.enabled); assertTrue(camera.frames(0, SystemClock.elapsedRealtime()).isEmpty()) }
            }
            compose.runOnIdle { assertEquals(0, notices.get()); assertEquals(0, failures.get()); assertEquals(1, maximumActive.get()) }
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                putString("live_camera_hardware", JSONObject().put("switches", 10).put("asr_starts", starts.get())
                    .put("microphone_ready", listening.get()).put("max_active_asr", maximumActive.get())
                    .put("recognition_failures", failures.get()).put("camera_status_speech", notices.get())
                    .put("elapsed_ms", SystemClock.elapsedRealtime() - began).put("success", true).toString())
            })
        } finally {
            compose.runOnIdle { enabled = false; camera.close() }
            compose.waitUntil(5_000) { active.get() == 0 }
        }
    }
}
