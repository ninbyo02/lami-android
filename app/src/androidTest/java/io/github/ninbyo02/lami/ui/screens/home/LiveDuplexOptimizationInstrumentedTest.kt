package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.content.Context
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.tts.*
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.Closeable
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real UI ownership and timing wiring, synthetic ASR/PCM/runtime handles. No mic, QNN or IR. */
@RunWith(AndroidJUnit4::class)
class LiveDuplexOptimizationInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)
    private lateinit var preferences: SettingsPreferences
    private var originalBackchannel = true
    private var originalAddress = false

    @Before fun prepare() = runBlocking {
        preferences = SettingsPreferences(compose.activity.applicationContext)
        originalBackchannel = preferences.liveConversationBackchannelFlow.first()
        originalAddress = preferences.liveConversationRequireAddressFlow.first()
        preferences.setLiveConversationBackchannel(true)
        preferences.setLiveConversationRequireAddress(false)
        compose.activity.runOnUiThread {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
            compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    @After fun restore() = runBlocking {
        preferences.setLiveConversationBackchannel(originalBackchannel)
        preferences.setLiveConversationRequireAddress(originalAddress)
    }

    private class Voice : LiveConversationSpeech {
        override val isSpeaking = MutableStateFlow(false)
        override val offlineVoiceAvailable = MutableStateFlow<Boolean?>(true)
        val prepared = CopyOnWriteArrayList<String>()
        var played = 0
        override suspend fun prepareBackchannel(text: String): FloatArray {
            prepared += text
            return floatArrayOf(0.1f)
        }
        override suspend fun playBackchannel(samples: FloatArray) { played++ }
        override fun speak(text: String) = error("No answer playback in this test")
        override fun stop() = Unit
        override fun shutdown() = Unit
    }
    private class Capture(val callbacks: ChatLiveSpeechCallbacks) {
        val result = CompletableDeferred<ChatLiveSpeechResult>()
        @Volatile var closed = false
    }
    private inner class Recognition : ChatLiveSpeechRecognition {
        val captures = Channel<Capture>(Channel.UNLIMITED)
        override suspend fun recognize(callbacks: ChatLiveSpeechCallbacks): ChatLiveSpeechResult {
            val capture = Capture(callbacks)
            captures.send(capture)
            return try { capture.result.await() } finally { capture.closed = true }
        }
        fun next(): Capture {
            var result: Capture? = null
            compose.waitUntil(8_000) {
                while (true) {
                    val candidate = captures.tryReceive().getOrNull() ?: break
                    if (!candidate.closed) { result = candidate; break }
                }
                result != null
            }
            return checkNotNull(result)
        }
    }

    @Test fun unsafeEchoSkipsAllCueSynthesisAndNewlySafeSpeechPreparesTheCurrentTopic() {
        val voice = Voice()
        val recognition = Recognition()
        val camera = LiveConversationCamera()
        var enabled by mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                ChatLiveConversationControls(ChatLiveConversationConfig(enabled, false, LiveConversationMicPreference.AUTO,
                    onQuestion = { _, _, _ -> error("No final request") }, backchannelVoice = voice,
                    camera = camera), cameraReady = true, framesAt = { _, _ -> emptyList() },
                    recognition = recognition, retainIntentRuntime = { null })
            }
        }
        val capture = recognition.next()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                runBlocking {
                    capture.callbacks.onListening()
                    capture.callbacks.audioFeedback.onEchoCancellationReady(false)
                    capture.callbacks.onSpeechStart()
                    capture.callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = true))
                    repeat(30) { capture.callbacks.onPartialTranscript("昨日の仕事は本当につらかった") }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            assertFalse("The active capture was replaced before echo became ready", capture.closed)
            assertTrue(voice.prepared.isEmpty())
            assertEquals(0, voice.played)
            compose.runOnIdle {
                runBlocking {
                    capture.callbacks.onPartialTranscript("今日の試験に合格しました")
                    capture.callbacks.audioFeedback.onEchoCancellationReady(true)
                }
            }
            compose.waitUntil(3_000) {
                compose.mainClock.advanceTimeByFrame()
                voice.prepared.size == 4 || capture.closed
            }
            assertFalse("The old echo callback must not update a replacement capture", capture.closed)
            assertEquals(listOf("よかった。", "いいね。", "うん。", "そうなんだ。"), voice.prepared.toList())
            compose.runOnIdle { runBlocking { capture.callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = false)) } }
            compose.mainClock.advanceTimeByFrame()
            SystemClock.sleep(360)
            compose.mainClock.advanceTimeBy(400)
            compose.waitForIdle()
            assertEquals(1, voice.played)
            compose.runOnIdle { capture.callbacks.onPartialTranscript("今日の試験に合格しました。") }
            compose.mainClock.advanceTimeBy(400)
            assertEquals(1, voice.played)
        } finally {
            compose.runOnIdle { enabled = false }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun liveRuntimeBindingSurvivesCaptureRestartsAndClosesWithItsOwner() {
        val recognition = Recognition()
        val camera = LiveConversationCamera()
        var enabled by mutableStateOf(true)
        var visible by mutableStateOf(true)
        var opened = 0
        var released = 0
        val retain: (Context) -> Closeable = {
            opened++
            Closeable { released++ }
        }
        compose.setContent {
            MaterialTheme {
                if (visible) ChatLiveConversationControls(ChatLiveConversationConfig(enabled, false,
                    LiveConversationMicPreference.AUTO, onQuestion = { _, _, _ -> false }, camera = camera),
                    cameraReady = false, framesAt = { _, _ -> emptyList() }, recognition = recognition,
                    retainIntentRuntime = retain)
            }
        }
        val first = recognition.next()
        compose.runOnIdle { assertEquals(1, opened); camera.request(true) }
        compose.runOnIdle {
            assertFalse(first.closed)
            assertEquals(1, opened)
            assertEquals(0, released)
            camera.request(false)
        }
        compose.runOnIdle {
            assertFalse(first.closed)
            first.result.complete(ChatLiveSpeechResult.NoSpeech)
        }
        recognition.next()
        compose.runOnIdle {
            assertTrue(first.closed)
            assertEquals(1, opened)
            assertEquals(0, released)
        }
        compose.runOnIdle { enabled = false }
        compose.runOnIdle { assertEquals(1, released); enabled = true }
        recognition.next()
        compose.runOnIdle { assertEquals(2, opened); visible = false }
        compose.runOnIdle { assertEquals(2, released) }
    }

    @Test fun diagnosticsShowQueueMutexWaitAndRequestedPathsWithoutClaimingNpuUtilization() {
        val latency = LiveConversationLatency { 1_100L }
        val turn = latency.begin(1_000, true)
        turn.mark("question_accepted", 1_100)
        turn.mark("tts_queued", 1_200)
        turn.mark("tts_prepare_start", 1_350)
        turn.mark("supertonic_mutex_wait_start", 1_400)
        turn.mark("supertonic_mutex_wait_end", 1_490)
        turn.voiceRequest(true, 1_490)
        turn.voiceRequest(false, 1_600)
        turn.voiceRequest(true, 1_700)
        turn.mark("audio_presented", 1_800)
        turn.mark("tts_finished", 2_000, status = "local_complete")
        val report = latency.snapshot.value
        compose.setContent {
            MaterialTheme {
                Column {
                    Text("ライブ会話の診断（試験用の値）")
                    LiveConversationLatencyPanel(report)
                }
            }
        }
        compose.onNodeWithTag("live-conversation-latency-details").performClick()
        compose.onNodeWithText("読み上げの順番待ち：150 ms").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("音声合成の実行待ち（初回）：90 ms").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("live-conversation-voice-requests").performScrollTo()
            .assertTextEquals("合成の要求経路：NPU 2区間／CPU 1区間")
        compose.onNodeWithText("要求した経路の回数です。NPUの実稼働時間や使用率ではありません。")
            .performScrollTo().assertIsDisplayed()
        File(compose.activity.filesDir, "live-duplex-diagnostics.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
