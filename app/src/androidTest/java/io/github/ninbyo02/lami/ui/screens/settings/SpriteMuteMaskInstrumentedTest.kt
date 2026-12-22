package io.github.ninbyo02.lami.ui.screens.settings

import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.data.SpriteFaceOffset
import io.github.ninbyo02.lami.data.SpriteMuteMaskColor
import io.github.ninbyo02.lami.data.SpriteMuteMaskConfig
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.SpriteSheetSelection
import io.github.ninbyo02.lami.data.boxesWithInternalIndex
import io.github.ninbyo02.lami.data.muteMaskRegions
import io.github.ninbyo02.lami.sprite.LamiSpriteSheetRepository
import io.github.ninbyo02.lami.sprite.SpriteSheetData
import io.github.ninbyo02.lami.sprite.SpriteSheetLoadResult
import io.github.ninbyo02.lami.ui.components.LamiSprite3x3
import io.github.ninbyo02.lami.ui.components.LamiSprite3x3FrameOverrides
import io.github.ninbyo02.lami.ui.components.LamiSprite3x3Layout
import io.github.ninbyo02.lami.ui.components.toFrameMaps
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SpriteMuteMaskInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun bundledMaskUsesTheApprovedPixelsOnEveryExpressionAndCanBeRemoved() {
        val resources = compose.activity.resources
        val bitmap = BitmapFactory.decodeResource(resources, R.drawable.lami_sprite_3x3_288)
        val white = BitmapFactory.decodeResource(resources, R.drawable.lami_mute_mask_white)
        val black = BitmapFactory.decodeResource(resources, R.drawable.lami_mute_mask_black)
        val config = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
        val sheet = SpriteSheetData(bitmap, bitmap.asImageBitmap(), config, SpriteSheetSelection(config), false)
        var frame by mutableIntStateOf(0)
        var show by mutableStateOf(false)
        var color by mutableStateOf(SpriteMuteMaskColor.WHITE)
        compose.setContent {
            val side = with(LocalDensity.current) { 88.toDp() }
            val draft = config.copy(muteMask = SpriteMuteMaskConfig(color = color))
            Box(Modifier.size(side).background(Color.Magenta).testTag("muteMaskPixels")) {
                LamiSprite3x3(
                    frameIndex = frame, sheetData = sheet, spriteSheetConfig = draft,
                    layout = LamiSprite3x3Layout(side),
                    frameOverrides = LamiSprite3x3FrameOverrides(frameMaps = draft.boxes.toFrameMaps(draft)),
                    showMuteMask = show, darkThemeOverride = false,
                )
            }
        }
        fun capture() = compose.onNodeWithTag("muteMaskPixels").captureToImage().asAndroidBitmap()
        val boxes = config.boxesWithInternalIndex()
        val regions = config.muteMaskRegions(isOverride = false)
        for (index in 0 until 9) {
            compose.runOnIdle { frame = index; show = false }
            val original = capture()
            assertEquals(88, original.width)
            assertEquals(88, original.height)
            compose.runOnIdle { show = true }
            val masked = capture()
            val box = boxes[index]
            val region = regions[index]
            for (y in 0 until 88) for (x in 0 until 88) {
                val u = x - (region.x - box.x)
                val v = y - (region.y - box.y)
                val maskPixel = if (u in 0 until white.width && v in 0 until white.height) white.getPixel(u, v) else 0
                val expected = if (android.graphics.Color.alpha(maskPixel) == 255) maskPixel else original.getPixel(x, y)
                assertEquals("frame ${index + 1}, $x,$y", expected, masked.getPixel(x, y))
            }
            compose.runOnIdle { show = false }
            assertTrue("Removing the mask must restore frame ${index + 1}", original.sameAs(capture()))
        }
        compose.runOnIdle { frame = 0; color = SpriteMuteMaskColor.BLACK; show = true }
        val masked = capture()
        val region = regions.first()
        val box = boxes.first()
        for (v in 0 until black.height) for (u in 0 until black.width) {
            val pixel = black.getPixel(u, v)
            if (android.graphics.Color.alpha(pixel) == 255) {
                assertEquals(pixel, masked.getPixel(region.x - box.x + u, region.y - box.y + v))
            }
        }
    }

    @Test fun spriteSettingsSavesColorSizeAndBothPositionAdjustments() {
        val context = compose.activity.applicationContext
        val preferences = SettingsPreferences(context)
        val originalSelection = runBlocking { preferences.spriteSheetSelection.first() }
        val original = runBlocking {
            (LamiSpriteSheetRepository.loadLamiSpriteSheet(context) as SpriteSheetLoadResult.Success).data
        }
        try {
            compose.setSpriteSettingsContentForTest()
            compose.onNodeWithTag("spriteTabAdjust").performClick()
            compose.awaitNodeWithTag("spriteAdjustMuteMask")
            compose.onNodeWithTag("spriteAdjustMuteMask").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMuteMaskReset").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMuteMaskBlack").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMuteMaskScalePlus").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMuteMaskXPlus").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMuteMaskYMinus").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMuteMaskFramePosition").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMuteMaskNext").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMuteMaskXMinus").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMuteMaskConfirm").performClick()
            compose.onNodeWithContentDescription("保存").performClick()
            val saved = runBlocking {
                withTimeout(15_000) {
                    preferences.spriteSheetSelection.first {
                        it.config.muteMask?.effectiveColor == SpriteMuteMaskColor.BLACK &&
                            it.config.muteMask?.scalePercent == 105
                    }.config
                }
            }
            val mask = requireNotNull(saved.muteMask)
            assertEquals(1, mask.offsetX)
            assertEquals(-1, mask.offsetY)
            assertEquals(listOf(SpriteFaceOffset(-1, 0)), mask.frameOffsets.orEmpty().filter { it != SpriteFaceOffset(0, 0) })
            assertEquals(original.config.mouthCrop, saved.mouthCrop)
            compose.recreateAndAwaitTag("spriteAdjustMuteMask")
            compose.onNodeWithTag("spriteAdjustMuteMask").performScrollTo().performClick()
            compose.onNodeWithTag("spriteMuteMaskBlack").performScrollTo().assertIsSelected()
            compose.onNodeWithText("サイズ 105%").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("キャンセル").performClick()
            compose.onNodeWithText("実表示プレビュー").performScrollTo().performClick()
            compose.onNodeWithTag("spritePreviewMuteMask").performScrollTo().performClick()
            compose.onNodeWithTag("spriteDisplayPreviewAvatar").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("閉じる").performClick()
        } finally {
            runBlocking {
                LamiSpriteSheetRepository.saveConfig(context, originalSelection.config, preferences.spriteSheetSelection.first())
            }
        }
    }
}
