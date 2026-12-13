package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import io.github.ninbyo02.lami.tts.LiveVoiceMouth
import io.github.ninbyo02.lami.tts.LiveVoiceOutput
import io.github.ninbyo02.lami.tts.LiveVoicePlayback
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.SpriteState
import java.io.File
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

/** Actual controls and sprites; no real ASR, audio playback, camera or appliance commands. */
@RunWith(AndroidJUnit4::class)
class LiveConversationAvatarInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)
    private lateinit var preferences: SettingsPreferences
    private var originalBackchannel = true
    private var originalAnimation = true
    private var originalAddress = false

    @Before fun prepare() = runBlocking {
        preferences = SettingsPreferences(compose.activity.applicationContext)
        originalBackchannel = preferences.liveConversationBackchannelFlow.first()
        originalAnimation = preferences.characterAnimationEnabledFlow.first()
        originalAddress = preferences.liveConversationRequireAddressFlow.first()
        preferences.setLiveConversationBackchannel(false)
        preferences.setCharacterAnimationEnabled(false)
        preferences.setLiveConversationRequireAddress(false)
        compose.activity.runOnUiThread {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
            compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    @After fun restore() = runBlocking {
        compose.mainClock.autoAdvance = true
        preferences.setLiveConversationBackchannel(originalBackchannel)
        preferences.setCharacterAnimationEnabled(originalAnimation)
        preferences.setLiveConversationRequireAddress(originalAddress)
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
                    val capture = captures.tryReceive().getOrNull() ?: break
                    if (!capture.closed) { result = capture; break }
                }
                result != null
            }
            return checkNotNull(result)
        }
    }

    private fun assertPhase(phase: LiveConversationAvatarPhase) {
        compose.onNodeWithTag("live-conversation-listening-avatar").assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, phase.description))
    }

    private fun saveRoot(name: String) {
        File(compose.activity.filesDir, name).outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun controlsFollowRealCaptureReplyAndRetryEvenWhenBackchannelsAreOff() {
        val recognition = Recognition()
        val camera = LiveConversationCamera() // Audio only, including when cameraReady is false.
        var enabled by mutableStateOf(true)
        var busy by mutableStateOf(false)
        var speaking by mutableStateOf(false)
        var turnError by mutableStateOf<String?>(null)
        var voiceUnavailable by mutableStateOf(false)
        val questions = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                ChatLiveConversationControls(ChatLiveConversationConfig(enabled, busy, LiveConversationMicPreference.AUTO,
                    onQuestion = { frames, text, _ -> assertTrue(frames.isEmpty()); questions += text; busy = true; true },
                    speaking = speaking, turnError = turnError, readAloudUnavailable = voiceUnavailable, camera = camera),
                    cameraReady = false, framesAt = { _, _ -> emptyList() }, recognition = recognition)
            }
        }
        try {
            val first = recognition.next()
            assertPhase(LiveConversationAvatarPhase.WAITING)
            compose.runOnIdle { voiceUnavailable = true }
            assertPhase(LiveConversationAvatarPhase.WAITING)
            compose.runOnIdle { first.callbacks.onListening(); first.callbacks.onSpeechStart() }
            assertPhase(LiveConversationAvatarPhase.HEARING)
            compose.runOnIdle { first.callbacks.onSpeechEnd() }
            assertPhase(LiveConversationAvatarPhase.TRANSCRIBING)
            compose.runOnIdle { first.result.complete(ChatLiveSpeechResult.Recognized("明日の予定を教えて")) }
            compose.waitUntil(5_000) { questions.size == 1 }
            assertPhase(LiveConversationAvatarPhase.THINKING)
            val second = recognition.next()
            compose.runOnIdle { speaking = true }
            assertPhase(LiveConversationAvatarPhase.SPEAKING)
            compose.runOnIdle { busy = false; speaking = false }
            assertPhase(LiveConversationAvatarPhase.WAITING)
            compose.runOnIdle { turnError = "回答を取得できませんでした。" }
            assertPhase(LiveConversationAvatarPhase.ERROR)
            compose.runOnIdle { turnError = null; second.result.complete(ChatLiveSpeechResult.Failed("聞き取りをやり直してください。")) }
            compose.onNodeWithTag("chat-live-conversation-retry").assertIsDisplayed().performClick()
            recognition.next()
            assertPhase(LiveConversationAvatarPhase.WAITING)
            compose.runOnIdle { second.callbacks.onSpeechStart(); second.callbacks.onSpeechEnd() }
            assertPhase(LiveConversationAvatarPhase.WAITING)
            assertEquals(listOf("明日の予定を教えて"), questions)
            saveRoot("live-avatar-controls.png")
        } finally { compose.runOnIdle { enabled = false } }
    }

    @Test fun cameraPreparationAndFailureHaveNoSuccessExpressionAndOffRestoresListening() {
        val recognition = Recognition()
        val camera = LiveConversationCamera().apply { request(true) }
        var enabled by mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                ChatLiveConversationControls(ChatLiveConversationConfig(enabled, false, LiveConversationMicPreference.AUTO,
                    onQuestion = { _, _, _ -> error("No submitted question") }, camera = camera),
                    cameraReady = camera.ready, framesAt = { _, _ -> emptyList() }, recognition = recognition)
            }
        }
        try {
            val old = recognition.next()
            assertPhase(LiveConversationAvatarPhase.PREPARING)
            compose.runOnIdle { camera.fail("カメラを利用できません。", camera.epoch) }
            assertPhase(LiveConversationAvatarPhase.ERROR)
            compose.runOnIdle { camera.request(false) }
            assertPhase(LiveConversationAvatarPhase.WAITING)
            compose.runOnIdle {
                assertFalse(old.closed)
                old.callbacks.onSpeechStart()
            }
            assertPhase(LiveConversationAvatarPhase.HEARING)
            compose.runOnIdle {
                old.callbacks.onSpeechEnd()
                old.result.complete(ChatLiveSpeechResult.NoSpeech)
            }
            recognition.next()
            assertPhase(LiveConversationAvatarPhase.WAITING)
            compose.runOnIdle { old.callbacks.onSpeechStart(); old.callbacks.onSpeechEnd() }
            assertPhase(LiveConversationAvatarPhase.WAITING)
        } finally { compose.runOnIdle { enabled = false }; camera.close() }
    }

    @Test fun renderedMouthTracksPlaybackThroughAPauseAndStopsWithoutStaleUpdates() {
        runBlocking { preferences.setCharacterAnimationEnabled(true) }
        val recognition = Recognition()
        val camera = LiveConversationCamera()
        val playback = LiveVoicePlayback()
        val voice = object : LiveConversationSpeech {
            override val isSpeaking = MutableStateFlow(true)
            override val offlineVoiceAvailable = MutableStateFlow<Boolean?>(true)
            override val playbackState = playback.state
            override fun speak(text: String) = Unit
            override fun stop() { playback.clear(); isSpeaking.value = false }
            override fun shutdown() = stop()
        }
        compose.setContent {
            val speaking by voice.isSpeaking.collectAsState()
            MaterialTheme {
                ChatLiveConversationControls(ChatLiveConversationConfig(true, speaking, LiveConversationMicPreference.AUTO,
                    onQuestion = { _, _, _ -> false }, speaking = speaking, backchannelVoice = voice, camera = camera,
                    onInterrupt = { voice.stop(); true }), cameraReady = false, framesAt = { _, _ -> emptyList() },
                    recognition = recognition, retainIntentRuntime = { null })
            }
        }
        recognition.next()
        assertPhase(LiveConversationAvatarPhase.THINKING)
        val track = requireNotNull(playback.begin(LiveVoiceOutput.PCM_REPLY))
        compose.runOnIdle { track.present(LiveVoiceMouth.CLOSED) }
        assertPhase(LiveConversationAvatarPhase.THINKING)
        fun pixels(): IntArray {
            val bitmap = compose.onNodeWithTag("live-conversation-listening-avatar").captureToImage().asAndroidBitmap()
            return IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }
        }
        compose.runOnIdle { track.present(LiveVoiceMouth.SMALL) }
        assertPhase(LiveConversationAvatarPhase.SPEAKING)
        val small = pixels()
        compose.runOnIdle { track.present(LiveVoiceMouth.OPEN) }
        val open = pixels()
        assertFalse(small.contentEquals(open))
        compose.runOnIdle { track.present(LiveVoiceMouth.CLOSED) }
        assertPhase(LiveConversationAvatarPhase.SPEAKING)
        val silent = pixels()
        assertFalse(open.contentEquals(silent))
        compose.runOnIdle { track.present(LiveVoiceMouth.OPEN) }
        assertArrayEquals(open, pixels())

        compose.onNodeWithTag("chat-live-conversation-interrupt").performClick()
        assertPhase(LiveConversationAvatarPhase.WAITING)
        compose.runOnIdle { track.present(LiveVoiceMouth.OPEN); track.close() }
        assertPhase(LiveConversationAvatarPhase.WAITING)
        assertNull(playback.state.value.output)
    }

    @Test fun aNewReplyOrErrorImmediatelyCancelsTheNodAndNeverReplaysAnOldCue() {
        var phase by mutableStateOf(LiveConversationAvatarPhase.WAITING)
        var serial by mutableStateOf(0L)
        var backchannels by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent { MaterialTheme { LiveConversationListeningAvatar(serial, "よかった。", phase, backchannelEnabled = backchannels) } }
        compose.runOnIdle { serial++ }
        compose.mainClock.advanceTimeBy(180)
        compose.onNodeWithTag("live-conversation-backchannel-phrase").assertTextEquals("よかった")
        compose.runOnIdle { phase = LiveConversationAvatarPhase.SPEAKING }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("live-conversation-backchannel-phrase").assertTextEquals("")
        assertPhase(LiveConversationAvatarPhase.SPEAKING)
        compose.runOnIdle { phase = LiveConversationAvatarPhase.ERROR; serial++ }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { phase = LiveConversationAvatarPhase.WAITING }
        compose.mainClock.advanceTimeBy(180)
        compose.onNodeWithTag("live-conversation-backchannel-phrase").assertTextEquals("")
        compose.runOnIdle { serial++ }
        compose.mainClock.advanceTimeBy(180)
        compose.onNodeWithTag("live-conversation-backchannel-phrase").assertTextEquals("よかった")
        compose.runOnIdle { backchannels = false }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("live-conversation-backchannel-phrase").assertTextEquals("")
        compose.runOnIdle { backchannels = true }
        compose.mainClock.advanceTimeBy(180)
        compose.onNodeWithTag("live-conversation-backchannel-phrase").assertTextEquals("")
    }

    @Test fun turningCharacterAnimationOffStopsTheSpriteAndNodWithoutHidingState() {
        var serial by mutableStateOf(0L)
        var animations by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent { MaterialTheme { LiveConversationListeningAvatar(serial, "大変だね。",
            LiveConversationAvatarPhase.HEARING, animationsEnabled = animations) } }
        compose.runOnIdle { serial++ }
        compose.mainClock.advanceTimeBy(120)
        compose.runOnIdle { animations = false }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { serial++ }
        compose.mainClock.advanceTimeBy(80)
        compose.onNodeWithTag("live-conversation-backchannel-phrase").assertTextEquals("大変だね")
        assertPhase(LiveConversationAvatarPhase.HEARING)
        fun pixels(): IntArray {
            val bitmap = compose.onNodeWithTag("live-conversation-listening-avatar").captureToImage().asAndroidBitmap()
            return IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }
        }
        val first = pixels()
        compose.mainClock.advanceTimeBy(500)
        assertArrayEquals(first, pixels())
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithTag("live-conversation-backchannel-phrase").assertTextEquals("")
    }

    @Test fun errorAvatarFollowsTheSelectedErrorAnimation() {
        runBlocking { preferences.saveSelectedKey(SpriteState.ERROR, "ErrorLight") }
        compose.setContent {
            MaterialTheme {
                LiveConversationListeningAvatar(0, null, LiveConversationAvatarPhase.ERROR, animationsEnabled = false)
            }
        }

        fun spritePixels(): IntArray {
            val bitmap = compose.onNodeWithTag("live-conversation-listening-avatar").captureToImage().asAndroidBitmap()
            val width = bitmap.width * 2 / 3 // Exclude the status badge.
            return IntArray(width * bitmap.height).also { bitmap.getPixels(it, 0, width, 0, 0, width, bitmap.height) }
        }

        assertPhase(LiveConversationAvatarPhase.ERROR)
        compose.waitUntil(5_000) {
            val pixels = spritePixels()
            pixels.any { it != pixels.first() }
        }
        val light = spritePixels()
        runBlocking { preferences.saveSelectedKey(SpriteState.ERROR, "ErrorHeavy") }
        compose.waitUntil(5_000) { !light.contentEquals(spritePixels()) }
        runBlocking { preferences.saveSelectedKey(SpriteState.ERROR, "ErrorLight") }
        compose.waitUntil(5_000) { light.contentEquals(spritePixels()) }
    }

    @Test fun allStateFacesAndBadgesFitInTheSameLayout() {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.background(MaterialTheme.colorScheme.surface).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("ライブ会話の表情と動作", style = MaterialTheme.typography.titleMedium)
                    for (pair in LiveConversationAvatarPhase.entries.chunked(2)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            for (phase in pair) {
                                Column(Modifier.width(150.dp)) {
                                    Text(phase.description, style = MaterialTheme.typography.labelMedium)
                                    LiveConversationListeningAvatar(0, null, phase, animationsEnabled = false)
                                }
                            }
                        }
                    }
                }
            }
        }
        saveRoot("live-avatar-states.png")
    }
}
