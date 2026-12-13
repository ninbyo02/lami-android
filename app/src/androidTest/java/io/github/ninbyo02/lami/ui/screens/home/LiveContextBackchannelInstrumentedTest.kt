package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt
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

/** Real Compose capture/control loop; synthetic transcripts and PCM ports, no mic, TTS or IR. */
@RunWith(AndroidJUnit4::class)
class LiveContextBackchannelInstrumentedTest {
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
        val played = CopyOnWriteArrayList<String>()
        override suspend fun prepareBackchannel(text: String): FloatArray {
            prepared += text
            return floatArrayOf((LIVE_BACKCHANNEL_PHRASES.indexOf(text) + 1) / 10f)
        }
        override suspend fun playBackchannel(samples: FloatArray) { played += LIVE_BACKCHANNEL_PHRASES[(samples.single() * 10).roundToInt() - 1] }
        override fun speak(text: String) = error("Not an answer playback test")
        override fun stop() = Unit
        override fun shutdown() = Unit
    }

    private class Capture(val callbacks: ChatLiveSpeechCallbacks) {
        val result = CompletableDeferred<ChatLiveSpeechResult>()
        @Volatile var closed = false
        fun pause(text: String) = runBlocking {
            callbacks.onListening()
            callbacks.audioFeedback.onEchoCancellationReady(true)
            callbacks.onSpeechStart()
            callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = true))
            callbacks.onPartialTranscript(text)
            callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking = false))
        }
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
                    val capture = captures.tryReceive().getOrNull() ?: break
                    if (!capture.closed) { result = capture; break }
                }
                result != null
            }
            return checkNotNull(result)
        }
    }

    private fun checkCue(text: String, expected: String) {
        val voice = Voice()
        val recognition = Recognition()
        var enabled by mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                ChatLiveConversationControls(ChatLiveConversationConfig(enabled, false, LiveConversationMicPreference.AUTO,
                    onQuestion = { _, _, _ -> error("A partial must not become a submitted question") }, backchannelVoice = voice),
                    cameraReady = true, framesAt = { _, _ -> emptyList() }, recognition = recognition)
            }
        }
        try {
            val capture = recognition.next()
            // The listening loop uses elapsedRealtime, while Compose scopes delay on a virtual
            // scheduler in this test. Advance both clocks across the actual quiet boundary.
            compose.mainClock.autoAdvance = false
            compose.runOnIdle { capture.pause(text) }
            compose.mainClock.advanceTimeByFrame()
            SystemClock.sleep(360)
            compose.mainClock.advanceTimeBy(400)
            compose.waitForIdle()
            assertTrue("expected=$expected prepared=${voice.prepared} closed=${capture.closed}", voice.played.isNotEmpty())
            assertEquals(listOf(expected), voice.played.toList())
            compose.runOnIdle { capture.callbacks.onPartialTranscript(text) }
            compose.waitForIdle()
            assertEquals(1, voice.played.size)
            assertFalse(voice.isSpeaking.value)
        } finally {
            compose.runOnIdle { enabled = false }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun happyStoryUsesAWarmCueInTheRealListeningLoop() = checkCue("今日の試験に合格しました", "よかった。")

    @Test fun aDifficultStoryDoesNotUseThePreparedNeutralOrCheerfulCue() = checkCue("昨日の仕事は本当につらかった", "そっか。")

    @Test fun anExplanationSelectsANewlyPreparedUnderstandingCue() = checkCue("つまりこのボタンで明るさを変えます", "なるほど。")

    @Test fun androidTextRulesKeepQuotedNegatedAndCommandTextOutOfCheerfulSpeech() {
        val cases = listOf(
            "＂今日の試験に合格しました＂と書いてある" to null,
            "テレビの番組表を開いてください" to null,
            "もし合格したら嬉しいです" to null,
            "合格して嬉しかったけど" to "うん。",
            "楽しかったわけではない" to "うん。",
            "嬉しいことは何もない" to "うん。",
            "昨日から眠れないのでつらい" to "そっか。",
            "今日は失敗して本当につらかった" to "そっか。",
        )
        for ((text, expected) in cases) {
            val policy = LiveConversationBackchannelPolicy()
            policy.beginUtterance()
            policy.onSpeechActivity(true, 0); policy.onTranscript(text); policy.onSpeechActivity(false, 1_000)
            val reaction = policy.takeReaction(1_320, LIVE_BACKCHANNEL_PHRASES.toSet())
            assertNotNull(text, reaction)
            assertEquals(text, expected, reaction?.phrase)
        }
    }

    @Test fun aSelectedCueAppearsWithTheNodWithoutReplayingAudio() {
        var serial by mutableStateOf(0L)
        var phrase by mutableStateOf<String?>(null)
        compose.mainClock.autoAdvance = false
        compose.setContent { MaterialTheme { LiveConversationListeningAvatar(serial, phrase, LiveConversationAvatarPhase.WAITING) } }
        compose.runOnIdle { phrase = "よかった。"; serial++ }
        compose.mainClock.advanceTimeBy(180)
        compose.onNodeWithTag("live-conversation-backchannel-phrase").assertTextEquals("よかった")
        File(compose.activity.filesDir, "live-context-backchannel.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
