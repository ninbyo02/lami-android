package io.github.ninbyo02.lami.ui.screens.home

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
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
import io.github.ninbyo02.lami.data.JapaneseVowel
import io.github.ninbyo02.lami.data.SpriteFaceOffset
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.SpriteVowelFrames
import io.github.ninbyo02.lami.data.boxesWithInternalIndex
import io.github.ninbyo02.lami.sprite.LamiSpriteSheetRepository
import io.github.ninbyo02.lami.tts.LiveVoiceMouth
import io.github.ninbyo02.lami.tts.LiveVoiceOutput
import io.github.ninbyo02.lami.tts.LiveVoicePlaybackState
import io.github.ninbyo02.lami.ui.components.HeaderAvatar
import io.github.ninbyo02.lami.ui.components.LamiSpriteStatus
import io.github.ninbyo02.lami.ui.components.LamiStatusSprite
import io.github.ninbyo02.lami.ui.components.LamiStatusSpriteFrameOverrides
import io.github.ninbyo02.lami.ui.components.LamiStatusSpriteOptions
import io.github.ninbyo02.lami.ui.components.LocalLamiAvatarPlayback
import io.github.ninbyo02.lami.ui.components.frameForPlayback
import io.github.ninbyo02.lami.ui.components.headerAvatarLayout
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
    fun cuePlaybackUsesNormalFramesEvenWithLegacyFaceCrop() {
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
        config.boxesWithInternalIndex().forEach { box ->
            paint.color = colors[box.frameIndex] ?: android.graphics.Color.WHITE
            canvas.drawRect(
                box.x.toFloat(), box.y.toFloat(),
                (box.x + box.width).toFloat(), (box.y + box.height).toFloat(), paint,
            )
            paint.color = android.graphics.Color.BLACK
            canvas.drawRect(
                (box.x + 24).toFloat(), (box.y + 16).toFloat(),
                (box.x + 64).toFloat(), (box.y + 56).toFloat(), paint,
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
                    // This point is inside the normal frame, outside the legacy face crop.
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
            assertEquals(config.copy(faceCrop = null), runBlocking { settings.spriteSheetSelection.first().config })
        } finally {
            runBlocking {
                LamiSpriteSheetRepository.resetOverride(context, settings.spriteSheetSelection.first()).getOrThrow()
                settings.clearAllPreferencesForTest()
                LamiSpriteSheetRepository.reload(context)
            }
        }
    }

    @Test
    fun replyPlaybackReplacesOnlyPermittedMouthsInEnabledAnimationsWithRecognizedVowels() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = SettingsPreferences(context)
        val config = requireNotNull(SpriteSheetConfig.default3x3().centeredGrid(288, 288)).copy(
            faceCrop = SpriteFaceCrop(48, List(9) { SpriteFaceOffset(16, 12) }),
            mouthFrames = SpriteMouthFrames(3, 5, 8, SpriteVowelFrames(1, 2, 4, 6, 7),
                vowelSyncEnabled = true, permittedFrames = listOf(0)),
            mouthMode = SpriteMouthMode.REGION,
            mouthCrop = SpriteMouthCrop(20, 10, List(9) { SpriteFaceOffset(26, 36) }),
        )
        val bitmap = Bitmap.createBitmap(288, 288, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.MAGENTA)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        val mouthColors = listOf(android.graphics.Color.BLACK, android.graphics.Color.CYAN, android.graphics.Color.YELLOW,
            android.graphics.Color.RED, android.graphics.Color.MAGENTA, android.graphics.Color.GREEN,
            android.graphics.Color.rgb(255, 128, 0), android.graphics.Color.WHITE, android.graphics.Color.BLUE)
        paint.color = android.graphics.Color.WHITE
        config.boxes.forEach { base ->
            canvas.drawRect(base.x.toFloat(), base.y.toFloat(), (base.x + base.width).toFloat(), (base.y + base.height).toFloat(), paint)
        }
        config.mouthCrop!!.regions(config.boxes).forEach { box ->
            paint.color = mouthColors[box.frameIndex]
            canvas.drawRect(box.x.toFloat(), box.y.toFloat(), (box.x + box.width).toFloat(), (box.y + box.height).toFloat(), paint)
        }
        val playback = MutableStateFlow(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY))
        val directStatus = mutableStateOf(LamiSpriteStatus.Speaking)
        val directBase = mutableIntStateOf(0)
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
                        val currentPlayback = playback.collectAsState()
                        LamiStatusSprite(
                            status = directStatus.value,
                            layout = headerAvatarLayout(48.dp),
                            options = LamiStatusSpriteOptions(debugOverlayEnabled = false),
                            frameOverrides = LamiStatusSpriteFrameOverrides(
                                frameIndexProvider = { directBase.intValue },
                                mouthFrameIndexProvider = { it.frameForPlayback(currentPlayback.value, true) },
                            ),
                            modifier = Modifier.testTag("direct-speech-mouth"),
                        )
                    }
                }
            }

            fun hasPose(tag: String, donorIndex: Int): Boolean {
                val image = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
                val outside = image.getPixel(image.width / 5, image.height / 5)
                val mouth = image.getPixel(image.width * 36 / 88, image.height * 41 / 88)
                fun rgb(pixel: Int) = listOf(
                    android.graphics.Color.red(pixel), android.graphics.Color.green(pixel), android.graphics.Color.blue(pixel),
                )
                return rgb(outside).all { it > 180 } && rgb(mouth).zip(rgb(mouthColors[donorIndex])).all { (actual, expected) ->
                    kotlin.math.abs(actual - expected) < 60
                }
            }

            fun assertPose(state: LiveVoicePlaybackState, donorIndex: Int) {
                compose.runOnIdle { playback.value = state }
                compose.waitUntil(timeoutMillis = 10_000) {
                    listOf("live-conversation-listening-avatar", "chat-header-mouth").all { tag ->
                        hasPose(tag, donorIndex)
                    }
                }
            }
            assertPose(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.CLOSED), 0)
            assertPose(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.SMALL), 0)
            assertPose(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.OPEN), 0)
            for (vowel in JapaneseVowel.entries) {
                val donor = requireNotNull(config.mouthFrames?.activeVowels?.frame(vowel))
                assertPose(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.OPEN, vowel = vowel), donor)
            }
            assertPose(LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.OPEN,
                isSentencePause = true, vowel = JapaneseVowel.E), 0)
            assertPose(LiveVoicePlaybackState(LiveVoiceOutput.ANDROID_REPLY, LiveVoiceMouth.SMALL, vowel = JapaneseVowel.U), 4)
            assertPose(LiveVoicePlaybackState(LiveVoiceOutput.ANDROID_REPLY, LiveVoiceMouth.SMALL), 0)
            assertPose(LiveVoicePlaybackState(), 0)
            compose.runOnIdle {
                playback.value = LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.OPEN, vowel = JapaneseVowel.A)
            }
            val speechStatuses = setOf(LamiSpriteStatus.Speaking, LamiSpriteStatus.TalkShort,
                LamiSpriteStatus.TalkLong, LamiSpriteStatus.TalkCalm)
            for (status in LamiSpriteStatus.entries) {
                compose.runOnIdle { directStatus.value = status; directBase.intValue = 0 }
                compose.waitUntil(timeoutMillis = 10_000) {
                    hasPose("direct-speech-mouth", if (status in speechStatuses) 1 else 0)
                }
                compose.runOnIdle { directBase.intValue = 8 }
                compose.waitUntil(timeoutMillis = 10_000) { hasPose("direct-speech-mouth", 8) }
            }
            // TalkShort uses the speaking frame sequence today, but its mouth permission is independent.
            runBlocking {
                settings.saveSpriteAnimationJson(
                    SpriteState.SPEAKING,
                    """{"animationKey":"TalkDefault","base":{"frames":[0],"intervalMs":1000},"insertion":{"enabled":false,"patterns":[]}}""",
                    LamiSpriteStatus.Speaking to false,
                )
                settings.saveSpriteAnimationJson(
                    SpriteState.LISTENING,
                    """{"animationKey":"Listening","base":{"frames":[0],"intervalMs":1000},"insertion":{"enabled":false,"patterns":[]}}""",
                    LamiSpriteStatus.Listening to true,
                )
            }
            val changedStatuses = speechStatuses - LamiSpriteStatus.Speaking + LamiSpriteStatus.Listening
            for (status in LamiSpriteStatus.entries) {
                compose.runOnIdle {
                    directStatus.value = status
                    directBase.intValue = 0
                }
                compose.waitUntil(timeoutMillis = 10_000) {
                    hasPose("direct-speech-mouth", if (status in changedStatuses) 1 else 0)
                }
                compose.runOnIdle { directBase.intValue = 8 }
                compose.waitUntil(timeoutMillis = 10_000) { hasPose("direct-speech-mouth", 8) }
            }
        } finally {
            runBlocking {
                LamiSpriteSheetRepository.resetOverride(context, settings.spriteSheetSelection.first()).getOrThrow()
                settings.clearAllPreferencesForTest()
                LamiSpriteSheetRepository.reload(context)
            }
        }
    }
}
