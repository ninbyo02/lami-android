package io.github.ninbyo02.lami.ui.screens.settings

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.sprite.LamiSpriteSheetRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SpriteMouthSettingsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun mouthSizePositionAndModeSurviveSavingAndReopeningSettings() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = SettingsPreferences(context)
        runBlocking {
            preferences.clearAllPreferencesForTest()
            LamiSpriteSheetRepository.resetOverride(context, preferences.spriteSheetSelection.first()).getOrThrow()
        }
        try {
            compose.setSpriteSettingsContentForTest()
            compose.onNodeWithTag("spriteTabAdjust").performClick()
            compose.awaitNodeWithTag("spriteAdjustMouthMode")
            compose.onNodeWithTag("spriteAdjustMouthMode").performScrollTo().performClick()
            compose.onNodeWithTag("spriteAdjustSizeIncrease").performScrollTo().performClick()
            compose.onNodeWithTag("spriteAdjustMouthHeightIncrease").performScrollTo().performClick()
            compose.onNodeWithTag("spriteAdjustMoveRight").performScrollTo().performClick()
            compose.onNodeWithTag("spriteAdjustCopyMouthOffset").performScrollTo().performClick()
            compose.onNodeWithContentDescription("保存").performClick()
            val saved = runBlocking {
                withTimeout(10_000) {
                    preferences.spriteSheetSelection.first {
                        it.config.mouthCrop?.let { crop -> crop.widthPx == 15 && crop.heightPx == 15 } == true
                    }.config
                }
            }
            assertEquals(SpriteMouthMode.REGION, saved.mouthMode)
            assertEquals(SpriteMouthFrames.standardComposition(9), saved.mouthFrames)
            val expected = SpriteMouthCrop.BUNDLED.offsets.first().copy(x = 38)
            assertEquals(List(9) { expected }, saved.mouthCrop?.offsets)

            compose.recreateAndAwaitTag("spriteAdjustMouthFrames")
            compose.onNodeWithTag("spriteAdjustMouthFrames").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMouthMode").performClick()
            compose.onNodeWithText("コマ全体の音声連動").performClick()
            compose.onNodeWithTag("spriteMouthConfirm").assertIsDisplayed().performClick()
            compose.onNodeWithContentDescription("保存").performClick()
            val changed = runBlocking {
                withTimeout(10_000) {
                    preferences.spriteSheetSelection.first { it.config.mouthMode == SpriteMouthMode.FULL_FRAME }.config
                }
            }
            assertEquals(saved.mouthCrop, changed.mouthCrop)
            assertEquals(saved.mouthFrames, changed.mouthFrames)
        } finally {
            runBlocking {
                LamiSpriteSheetRepository.resetOverride(context, preferences.spriteSheetSelection.first()).getOrThrow()
                preferences.clearAllPreferencesForTest()
                LamiSpriteSheetRepository.reload(context)
            }
        }
    }
}
