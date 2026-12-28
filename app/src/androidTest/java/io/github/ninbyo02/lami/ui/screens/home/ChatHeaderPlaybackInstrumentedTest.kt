package io.github.ninbyo02.lami.ui.screens.home

import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.tts.LamiSupertonicNpuBundle
import io.github.ninbyo02.lami.tts.LamiVoiceEngineFactory
import io.github.ninbyo02.lami.tts.LivePcmSentencePauses
import io.github.ninbyo02.lami.tts.LiveVoiceMouth
import io.github.ninbyo02.lami.tts.LiveVoiceOutput
import io.github.ninbyo02.lami.tts.LiveVoicePlayback
import io.github.ninbyo02.lami.tts.LiveVoicePlaybackState
import io.github.ninbyo02.lami.tts.playVoicePcm
import io.github.ninbyo02.lami.ui.components.HeaderAvatar
import io.github.ninbyo02.lami.ui.components.LocalAllowSpriteAnimationsInTests
import io.github.ninbyo02.lami.ui.components.LocalLamiAvatarPlayback
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.SpriteState
import io.github.ninbyo02.lami.viewmodels.LamiState
import io.github.ninbyo02.lami.viewmodels.LamiStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class ChatHeaderPlaybackInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before fun showTheTestActivity() = compose.runOnIdle {
        compose.activity.setShowWhenLocked(true)
        compose.activity.setTurnScreenOn(true)
        compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    @Test fun avatarUsesThinkingDuringInferenceAndSpeakingDuringTts() {
        val playback = LiveVoicePlayback()
        var reportedStatus by mutableStateOf(LamiStatus.READY)
        var reportedState by mutableStateOf<LamiState>(LamiState.Idle)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalLamiAvatarPlayback provides playback.state) {
                    HeaderAvatar(
                        baseUrl = "",
                        selectedModel = "test-model",
                        lastError = null,
                        lamiStatus = reportedStatus,
                        lamiState = reportedState,
                        availableModels = emptyList(),
                        onSelectModel = {},
                        onNavigateSettings = {},
                    )
                }
            }
        }
        waitForSpriteDebug("resolvedStatus=Ready spriteState=READY")
        compose.runOnIdle {
            reportedStatus = LamiStatus.CONNECTING
            reportedState = LamiState.Thinking
        }
        waitForSpriteDebug("resolvedStatus=Thinking spriteState=THINKING")
        compose.runOnIdle {
            reportedStatus = LamiStatus.TALKING
            reportedState = LamiState.Speaking(60)
        }
        waitForSpriteDebug("resolvedStatus=Thinking spriteState=THINKING")

        val speech = compose.runOnIdle {
            requireNotNull(playback.begin(LiveVoiceOutput.ANDROID_REPLY)).also {
                it.present(LiveVoiceMouth.SMALL)
            }
        }
        waitForSpriteDebug("resolvedStatus=Speaking spriteState=SPEAKING")
        compose.runOnIdle { speech.close() }
        waitForSpriteDebug("resolvedStatus=Thinking spriteState=THINKING")

        compose.runOnIdle {
            reportedStatus = LamiStatus.READY
            reportedState = LamiState.Idle
        }
        waitForSpriteDebug("resolvedStatus=Ready spriteState=READY")
    }

    @Test fun codexHeavyErrorKeepsAnimatingAndLightErrorReturnsToReadyAfterSpeech() = runBlocking {
        val preferences = SettingsPreferences(compose.activity.applicationContext)
        preferences.clearAllPreferencesForTest()
        try {
            preferences.setCharacterAnimationEnabled(true)
            preferences.saveSpriteAnimationJson(SpriteState.ERROR, """
                {"animationKey":"ErrorLight","base":{"frames":[7,5],"intervalMs":200},
                 "insertion":{"enabled":true,"patterns":[{"frames":[6],"weight":1,"intervalMs":600}],
                              "everyNLoops":1,"probabilityPercent":100,"exclusive":false}}
            """.trimIndent())
            val playback = LiveVoicePlayback()
            val speech = requireNotNull(playback.begin(LiveVoiceOutput.ANDROID_REPLY))
            speech.present(LiveVoiceMouth.SMALL)
            var status by mutableStateOf(LamiStatus.ERROR)
            var showSpriteDebug by mutableStateOf(true)
            val dismissLightError: () -> Unit = { status = LamiStatus.READY }
            val epoch = SystemClock.uptimeMillis()

            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(
                        LocalLamiAvatarPlayback provides playback.state,
                        LocalAllowSpriteAnimationsInTests provides true,
                    ) {
                        HeaderAvatar(
                            baseUrl = "",
                            selectedModel = "test-model",
                            lastError = "Codex connection timed out",
                            lamiStatus = status,
                            lamiState = LamiState.Idle,
                            availableModels = emptyList(),
                            onSelectModel = {},
                            onNavigateSettings = {},
                            debugOverlayEnabled = showSpriteDebug,
                            syncEpochMs = epoch,
                            onLightErrorCycleFinished = dismissLightError,
                        )
                    }
                }
            }
            waitForSpriteDebug("resolvedStatus=Speaking spriteState=SPEAKING")
            compose.mainClock.autoAdvance = false
            compose.runOnIdle { speech.close() }
            waitForSpriteDebug("resolvedStatus=ErrorHeavy spriteState=ERROR", advanceClock = true)
            waitForSpriteDebug("baseFrames=[2, 3, 2, 2, 2] baseIntervalMs=300", advanceClock = true)
            compose.mainClock.advanceTimeBy(1_600)
            compose.runOnIdle { showSpriteDebug = false }
            compose.mainClock.advanceTimeByFrame()
            val avatar = compose.onNodeWithContentDescription("Lami コントロールを開く")
            val firstImage = avatar.captureToImage().asAndroidBitmap()
            val stillAnimating = (1..10).any {
                compose.mainClock.advanceTimeBy(96)
                !firstImage.sameAs(avatar.captureToImage().asAndroidBitmap())
            }
            assertTrue("The heavy error avatar must keep changing after its first cycle", stillAnimating)
            compose.runOnIdle {
                assertEquals(LamiStatus.ERROR, status)
                showSpriteDebug = true
            }

            preferences.saveSelectedKey(SpriteState.ERROR, "ErrorLight")
            waitForSpriteDebug("baseFrames=[7, 5] baseIntervalMs=200", advanceClock = true)
            compose.mainClock.advanceTimeBy(64)
            assertEquals(6, currentFrame())
            compose.mainClock.advanceTimeBy(600)
            assertEquals(7, currentFrame())
            compose.mainClock.advanceTimeBy(200)
            assertEquals(5, currentFrame())
            compose.mainClock.advanceTimeBy(220)
            waitForSpriteDebug("resolvedStatus=Ready spriteState=READY", advanceClock = true)
        } finally {
            compose.mainClock.autoAdvance = true
            preferences.clearAllPreferencesForTest()
        }
    }

    @Test fun pcmPlaybackUsesTheSavedSpeakingAnimationAndRestsAtSentenceBoundaries() = runBlocking {
        val preferences = SettingsPreferences(compose.activity.applicationContext)
        val savedAnimation = preferences.characterAnimationEnabledFlow.first()
        val savedSheet = preferences.spriteCurrentSheetOverrideEnabled.first()
        val savedThinking = preferences.spriteAnimationJsonFlow(SpriteState.THINKING).first()
        val savedSpeaking = preferences.spriteAnimationJsonFlow(SpriteState.SPEAKING).first()
        preferences.setCharacterAnimationEnabled(true)
        if (savedSheet) preferences.saveSpriteCurrentSheetOverrideEnabled(false)
        preferences.saveSpriteAnimationJson(SpriteState.THINKING, """
            {"animationKey":"Thinking","base":{"frames":[7,7,7,7,7,7,7,7],"intervalMs":120},
             "insertion":{"enabled":true,"patterns":[{"frames":[8],"weight":1,"intervalMs":120}],
                          "everyNLoops":4,"probabilityPercent":100,"cooldownLoops":4,"exclusive":false}}
        """.trimIndent())
        preferences.saveSpriteAnimationJson(SpriteState.SPEAKING, """
            {"animationKey":"TalkDefault","base":{"frames":[2,3],"intervalMs":120},
             "insertion":{"enabled":true,"patterns":[{"frames":[4],"weight":1,"intervalMs":120}],
                          "everyNLoops":2,"probabilityPercent":100,"cooldownLoops":1,"exclusive":false}}
        """.trimIndent())
        val playback = LiveVoicePlayback()
        var reportedState by mutableStateOf<LamiState>(LamiState.Speaking(30))
        var epoch by mutableStateOf(SystemClock.uptimeMillis())
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(
                        LocalLamiAvatarPlayback provides playback.state,
                        LocalAllowSpriteAnimationsInTests provides true,
                    ) {
                        HeaderAvatar(
                            baseUrl = "",
                            selectedModel = "test-model",
                            lastError = null,
                            lamiStatus = LamiStatus.TALKING,
                            lamiState = reportedState,
                            availableModels = emptyList(),
                            onSelectModel = {},
                            onNavigateSettings = {},
                            debugOverlayEnabled = true,
                            syncEpochMs = epoch,
                        )
                    }
                }
            }
            waitForSpriteDebug("baseFrames=[7, 7, 7, 7, 7, 7, 7, 7] baseIntervalMs=120")
            compose.mainClock.autoAdvance = false
            var blinked = false
            var returnedToThinking = false
            repeat(72) { step ->
                if (step % 6 == 0) compose.runOnIdle {
                    reportedState = LamiState.Speaking(30 + step * 5)
                    epoch += 1
                }
                compose.mainClock.advanceTimeBy(64)
                val frame = currentFrame()
                assertTrue("Thinking displayed frame ${frame + 1}", frame == 7 || frame == 8)
                if (frame == 8) blinked = true
                if (blinked && frame == 7) returnedToThinking = true
            }
            assertTrue("The saved Thinking insertion must show frame 9", blinked)
            assertTrue("The sprite must return to frame 8 after the blink", returnedToThinking)

            val track = compose.runOnIdle { requireNotNull(playback.begin(LiveVoiceOutput.PCM_REPLY)) }
            compose.runOnIdle { track.present(LiveVoiceMouth.SMALL) }
            waitForSpriteDebug("resolvedStatus=Speaking spriteState=SPEAKING", advanceClock = true)
            waitForSpriteDebug("baseFrames=[2, 3] baseIntervalMs=120", advanceClock = true)
            val speechFrames = mutableSetOf<Int>()
            for (mouth in LiveVoiceMouth.entries) {
                compose.runOnIdle { track.present(mouth) }
                repeat(8) {
                    compose.mainClock.advanceTimeBy(48)
                    speechFrames += currentFrame()
                }
                compose.onNodeWithText("resolvedStatus=Speaking spriteState=SPEAKING", substring = true,
                    useUnmergedTree = true).assertExists()
            }
            assertEquals(setOf(2, 3, 4), speechFrames)

            compose.runOnIdle { track.present(LiveVoiceMouth.CLOSED, isSentencePause = true) }
            waitForSpriteDebug("resolvedStatus=Ready spriteState=READY", advanceClock = true)
            compose.runOnIdle { track.present(LiveVoiceMouth.OPEN) }
            waitForSpriteDebug("resolvedStatus=Speaking spriteState=SPEAKING", advanceClock = true)
            waitForSpriteDebug("baseFrames=[2, 3] baseIntervalMs=120", advanceClock = true)

            compose.runOnIdle { playback.clear(); track.present(LiveVoiceMouth.OPEN); track.close() }
            waitForSpriteDebug("resolvedStatus=Thinking spriteState=THINKING", advanceClock = true)
            waitForSpriteDebug("baseFrames=[7, 7, 7, 7, 7, 7, 7, 7] baseIntervalMs=120", advanceClock = true)
            assertEquals(7, currentFrame())

            compose.mainClock.autoAdvance = true
            preferences.saveSpriteAnimationJson(SpriteState.THINKING, """
                {"animationKey":"Thinking","base":{"frames":[6],"intervalMs":120},"insertion":{"enabled":false}}
            """.trimIndent())
            waitForSpriteDebug("baseFrames=[6] baseIntervalMs=120")
            assertEquals(6, currentFrame())
        } finally {
            compose.mainClock.autoAdvance = true
            if (savedThinking != null) preferences.saveSpriteAnimationJson(SpriteState.THINKING, savedThinking)
            if (savedSpeaking != null) preferences.saveSpriteAnimationJson(SpriteState.SPEAKING, savedSpeaking)
            preferences.setCharacterAnimationEnabled(savedAnimation)
            if (savedSheet) preferences.saveSpriteCurrentSheetOverrideEnabled(true)
        }
    }

    @Test fun theChatVoicePublishesOnlyPresentedSupertonicPcmAndClosesOnStop() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("chatHeaderPlayback") == "true")
        val waitingToPlay = CompletableDeferred<Unit>()
        val allowPlayback = CompletableDeferred<Unit>()
        val sentences = CompletableDeferred<LivePcmSentencePauses>()
        val voice = compose.runOnIdle {
            LamiVoiceEngineFactory.createForChat(
                compose.activity,
                flowOf(LamiSupertonicNpuBundle.MODEL_ID),
                playPcm = { chunks, started ->
                    sentences.complete(checkNotNull(currentCoroutineContext()[LivePcmSentencePauses]))
                    playVoicePcm(chunks, started, null,
                        onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) },
                        onTrackDrained = {},
                        prepareTrackBeforePcm = true,
                        beforePlay = { waitingToPlay.complete(Unit); allowPlayback.await() })
                },
            )
        }
        try {
            compose.runOnIdle {
                voice.speakForReply(1, "明日の朝はいつもより早めに出発する予定です。\n\n前の日に服を選んでおくと楽になります。")
            }
            withTimeout(45_000) { waitingToPlay.await() }
            val progress = withTimeout(5_000) { sentences.await() }
            assertTrue(voice.isSpeaking.value)
            assertEquals(LiveVoicePlaybackState(), voice.playbackState.value)
            val releasedAt = SystemClock.elapsedRealtime()
            allowPlayback.complete(Unit)
            suspend fun awaitVoice() = withTimeout(20_000) {
                voice.playbackState.first { it.output == LiveVoiceOutput.PCM_REPLY && it.mouth != LiveVoiceMouth.CLOSED }
            }
            awaitVoice()
            val presentedAt = SystemClock.elapsedRealtime()
            withTimeout(20_000) {
                val pause = LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.CLOSED, isSentencePause = true)
                while (progress.completedSentences != 1 || voice.playbackState.value != pause) delay(10)
            }
            awaitVoice()
            compose.runOnIdle { voice.stop() }
            withTimeout(10_000) { voice.playbackState.first { it.output == null } }
            withTimeout(10_000) { voice.isSpeaking.first { !it } }
            assertEquals(LiveVoicePlaybackState(), voice.playbackState.value)
            instrumentation.sendStatus(0, Bundle().apply {
                putString("chat_header_playback", JSONObject().put("muted", true)
                    .put("closed_during_startup", true).put("closed_between_sentences", true)
                    .put("closed_after_stop", true).put("play_to_presented_ms", presentedAt - releasedAt).toString())
            })
        } finally {
            allowPlayback.complete(Unit)
            voice.shutdownAndAwait()
        }
    }

    private fun waitForSpriteDebug(text: String, advanceClock: Boolean = false) {
        try {
            compose.waitUntil(5_000) {
                if (advanceClock) compose.mainClock.advanceTimeByFrame()
                compose.onAllNodesWithText(text, substring = true, useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError("Expected $text\n${compose.onRoot(useUnmergedTree = true).printToString()}", failure)
        }
    }

    private fun currentFrame(): Int {
        val node = compose.onNodeWithText("currentFrameIndex=", substring = true, useUnmergedTree = true)
        val debugText = node.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        return debugText.substringAfter("currentFrameIndex=").substringBefore('\n').toInt()
    }
}
