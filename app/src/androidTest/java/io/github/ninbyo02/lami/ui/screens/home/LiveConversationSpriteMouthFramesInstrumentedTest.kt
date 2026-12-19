package io.github.ninbyo02.lami.ui.screens.home

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.data.SpriteFaceCrop
import io.github.ninbyo02.lami.data.SpriteFaceOffset
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.sprite.LamiSpriteSheetRepository
import io.github.ninbyo02.lami.tts.LiveVoiceMouth
import io.github.ninbyo02.lami.tts.LiveVoiceOutput
import io.github.ninbyo02.lami.tts.LiveVoicePlaybackState
import io.github.ninbyo02.lami.ui.components.HeaderAvatar
import io.github.ninbyo02.lami.ui.components.LocalLamiAvatarPlayback
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.SpriteState
import io.github.ninbyo02.lami.viewmodels.LamiState
import io.github.ninbyo02.lami.viewmodels.LamiStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class LiveConversationSpriteMouthFramesInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun cuePlaybackSelectsConfiguredMouthFramesAndFaceCrop() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = SettingsPreferences(context)
        val config = requireNotNull(SpriteSheetConfig.default3x3().centeredGrid(288, 288)).copy(
            faceCrop = SpriteFaceCrop(40, List(9) { SpriteFaceOffset(24, 16) }),
            mouthFrames = SpriteMouthFrames(3, 5, 8),
        )
        val colors = mapOf(
            3 to android.graphics.Color.RED,
            5 to android.graphics.Color.GREEN,
            8 to android.graphics.Color.BLUE,
        )
        val bitmap = Bitmap.createBitmap(288, 288, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.BLACK)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        config.displayBoxes(useFaceCrop = true).forEach { box ->
            paint.color = colors[box.frameIndex] ?: android.graphics.Color.WHITE
            canvas.drawRect(
                box.x.toFloat(), box.y.toFloat(),
                (box.x + box.width).toFloat(), (box.y + box.height).toFloat(), paint,
            )
        }
        val playback = MutableStateFlow(LiveVoicePlaybackState(output = LiveVoiceOutput.CUE))
        runBlocking {
            settings.clearAllPreferencesForTest()
            LamiSpriteSheetRepository.applyOverride(context, bitmap, config, settings.spriteSheetSelection.first())
                .getOrThrow()
        }
        try {
            compose.setContent {
                MaterialTheme {
                    LiveConversationListeningAvatar(
                        reactionSerial = 0,
                        phrase = null,
                        phase = LiveConversationAvatarPhase.WAITING,
                        playback = playback,
                        output = LiveVoiceOutput.CUE,
                    )
                }
            }
            fun assertPose(mouth: LiveVoiceMouth, expectedChannel: Int) {
                compose.runOnIdle { playback.value = playback.value.copy(mouth = mouth) }
                compose.waitUntil(timeoutMillis = 10_000) {
                    val image = compose.onNodeWithTag("live-conversation-listening-avatar")
                        .captureToImage().asAndroidBitmap()
                    // A point near the corner is inside the enlarged face region.
                    // With the normal crop it would be black.
                    val pixel = image.getPixel(image.width / 5, image.height / 5)
                    val channels = listOf(
                        android.graphics.Color.red(pixel),
                        android.graphics.Color.green(pixel),
                        android.graphics.Color.blue(pixel),
                    )
                    channels[expectedChannel] > 180 &&
                        channels.withIndex().all { (index, value) -> index == expectedChannel || value < 60 }
                }
            }
            assertPose(LiveVoiceMouth.CLOSED, 0)
            assertPose(LiveVoiceMouth.SMALL, 1)
            assertPose(LiveVoiceMouth.OPEN, 2)
            assertEquals(config, runBlocking { settings.spriteSheetSelection.first().config })
        } finally {
            runBlocking {
                LamiSpriteSheetRepository.resetOverride(context, settings.spriteSheetSelection.first()).getOrThrow()
                settings.clearAllPreferencesForTest()
                LamiSpriteSheetRepository.reload(context)
            }
        }
    }

    @Test
    fun replyPlaybackChangesOnlyTheMouthInLiveAndChatAndClosesDuringPauses() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = SettingsPreferences(context)
        val config = requireNotNull(SpriteSheetConfig.default3x3().centeredGrid(288, 288)).copy(
            faceCrop = SpriteFaceCrop(48, List(9) { SpriteFaceOffset(16, 12) }),
            mouthFrames = SpriteMouthFrames(3, 5, 8),
            mouthMode = SpriteMouthMode.REGION,
            mouthCrop = SpriteMouthCrop(20, 10, List(9) { SpriteFaceOffset(26, 36) }),
        )
        val bitmap = Bitmap.createBitmap(288, 288, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.MAGENTA)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        val base = config.boxes.first()
        paint.color = android.graphics.Color.WHITE
        canvas.drawRect(base.x.toFloat(), base.y.toFloat(), (base.x + base.width).toFloat(), (base.y + base.height).toFloat(), paint)
        config.mouthCrop!!.regions(config.boxes).forEach { box ->
            paint.color = when (box.frameIndex) {
                3 -> android.graphics.Color.RED
                5 -> android.graphics.Color.GREEN
                8 -> android.graphics.Color.BLUE
                else -> android.graphics.Color.BLACK
            }
            canvas.drawRect(box.x.toFloat(), box.y.toFloat(), (box.x + box.width).toFloat(), (box.y + box.height).toFloat(), paint)
        }
        val playback = MutableStateFlow(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY))
        runBlocking {
            settings.clearAllPreferencesForTest()
            LamiSpriteSheetRepository.applyOverride(context, bitmap, config, settings.spriteSheetSelection.first())
                .getOrThrow()
            settings.saveSpriteAnimationJson(
                SpriteState.SPEAKING,
                """{"animationKey":"TalkDefault","base":{"frames":[0],"intervalMs":1000},"insertion":{"enabled":false,"patterns":[]}}""",
            )
            settings.saveSpriteAnimationJson(
                SpriteState.READY,
                """{"animationKey":"Ready","base":{"frames":[0],"intervalMs":1000},"insertion":{"enabled":false,"patterns":[]}}""",
            )
        }
        try {
            compose.setContent {
                MaterialTheme {
                    Column {
                        LiveConversationListeningAvatar(
                            reactionSerial = 0,
                            phrase = null,
                            phase = LiveConversationAvatarPhase.SPEAKING,
                            playback = playback,
                            output = LiveVoiceOutput.PCM_REPLY,
                        )
                        CompositionLocalProvider(LocalLamiAvatarPlayback provides playback) {
                            HeaderAvatar(
                                baseUrl = "",
                                selectedModel = "test-model",
                                lastError = null,
                                lamiStatus = LamiStatus.READY,
                                lamiState = LamiState.Idle,
                                availableModels = emptyList(),
                                onSelectModel = {},
                                onNavigateSettings = {},
                                modifier = Modifier.testTag("chat-header-mouth"),
                                initialAvatarSize = 48.dp,
                                debugOverlayEnabled = false,
                                applyHeaderAvatarModifier = false,
                            )
                        }
                    }
                }
            }

            fun assertPose(state: LiveVoicePlaybackState, channel: Int?) {
                compose.runOnIdle { playback.value = state }
                compose.waitUntil(timeoutMillis = 10_000) {
                    listOf("live-conversation-listening-avatar", "chat-header-mouth").all { tag ->
                        val image = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
                        val outside = image.getPixel(image.width / 5, image.height / 5)
                        val mouth = image.getPixel(image.width / 2, image.height * 3 / 5)
                        fun rgb(pixel: Int) = listOf(
                            android.graphics.Color.red(pixel), android.graphics.Color.green(pixel), android.graphics.Color.blue(pixel),
                        )
                        rgb(outside).all { it > 180 } && rgb(mouth).withIndex().all { (i, value) ->
                            if (i == channel) value > 180 else value < 60
                        }
                    }
                }
            }
            assertPose(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.CLOSED), 0)
            assertPose(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.SMALL), 1)
            assertPose(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.OPEN), 2)
            assertPose(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.OPEN, isSentencePause = true), 0)
            assertPose(LiveVoicePlaybackState(LiveVoiceOutput.ANDROID_REPLY, LiveVoiceMouth.SMALL), 1)
            assertPose(LiveVoicePlaybackState(), null)
        } finally {
            runBlocking {
                LamiSpriteSheetRepository.resetOverride(context, settings.spriteSheetSelection.first()).getOrThrow()
                settings.clearAllPreferencesForTest()
                LamiSpriteSheetRepository.reload(context)
            }
        }
    }
}
