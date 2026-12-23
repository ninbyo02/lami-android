package io.github.ninbyo02.lami.ui.screens.settings

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.ninbyo02.lami.data.SpriteFaceOffset
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.SpriteSheetSelection
import io.github.ninbyo02.lami.data.SpriteVowelFrames
import io.github.ninbyo02.lami.data.boxesWithInternalIndex
import io.github.ninbyo02.lami.sprite.SpriteSheetData
import io.github.ninbyo02.lami.ui.theme.OllamaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SpriteDisplayPreviewInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun previewRespectsFrameAndAnimationPermissionsAndRestoresTheOriginalMouth() {
        val sheet = testSheet(registered = true)
        val allowed = mutableStateOf(true)
        compose.setContent {
            OllamaTheme(darkTheme = false, dynamicColor = false) {
                SpriteDisplayPreviewDialog(sheet, sheet.config, null, false, {}, allowMouthReplacement = allowed.value)
            }
        }
        compose.onNodeWithText("ライト").performClick()
        compose.onNodeWithTag("spritePreviewMouth_A").performClick()
        compose.onNodeWithTag("spritePreviewMouthStatus").assertTextEquals("元の口（差し替え対象外）")
        awaitMouth(Color.BLACK)

        compose.onNodeWithText("次へ").performClick()
        compose.onNodeWithTag("spritePreviewMouthStatus").assertTextEquals("あ・7番の口")
        awaitMouth(Color.RED)
        listOf(
            Triple("I", "い・3番の口", Color.BLUE),
            Triple("U", "う・4番の口", Color.CYAN),
            Triple("E", "え・6番の口", Color.MAGENTA),
            Triple("O", "お・9番の口", Color.YELLOW),
        ).forEach { (pose, status, color) ->
            compose.onNodeWithTag("spritePreviewMouth_$pose").performClick()
            compose.onNodeWithTag("spritePreviewMouthStatus").assertTextEquals(status)
            awaitMouth(color)
        }
        compose.onNodeWithTag("spritePreviewMouth_Original").performClick()
        awaitMouth(Color.GREEN)

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("spritePreviewMouthPlay").performClick()
            compose.mainClock.advanceTimeBy(250)
            compose.onNodeWithTag("spritePreviewMouthStatus").assertTextEquals("あ・7番の口")
            awaitMouth(Color.RED)
            compose.onNodeWithTag("spritePreviewMouthPlay").performClick()
            compose.mainClock.advanceTimeByFrame()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag("spritePreviewMouthStatus").assertTextEquals("元の口")
        awaitMouth(Color.GREEN)

        compose.onNodeWithTag("spritePreviewMouth_A").performClick()
        awaitMouth(Color.RED)
        compose.runOnIdle { allowed.value = false }
        compose.onNodeWithTag("spritePreviewMouthStatus").assertTextEquals("口形差し替え OFF")
        compose.onNodeWithTag("spritePreviewMouth_A").assertIsNotEnabled()
        compose.onNodeWithTag("spritePreviewMouthPlay").assertIsNotEnabled().assertIsOff()
        awaitMouth(Color.GREEN)
    }

    @Test fun previewDoesNotInventVowelsBeforeTheirMouthShapesAreRegistered() {
        val sheet = testSheet(registered = false)
        compose.setContent {
            OllamaTheme(darkTheme = false, dynamicColor = false) {
                SpriteDisplayPreviewDialog(sheet, sheet.config, null, false, {}, initialFrame = 1)
            }
        }
        compose.onNodeWithText("ライト").performClick()
        compose.onNodeWithTag("spritePreviewMouthStatus").assertTextEquals("口形未設定")
        compose.onNodeWithTag("spritePreviewMouth_A").assertIsNotEnabled()
        compose.onNodeWithTag("spritePreviewMouthPlay").assertIsNotEnabled()
        awaitMouth(Color.GREEN)
    }

    private fun testSheet(registered: Boolean): SpriteSheetData {
        val bundled = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
        val crop = SpriteMouthCrop(24, 24, List(9) { SpriteFaceOffset(32, 44) })
        val config = bundled.copy(
            mouthCrop = crop,
            mouthFrames = SpriteMouthFrames(
                0, 1, 2,
                vowelFrames = SpriteVowelFrames(6, 2, 3, 5, 8).takeIf { registered },
                permittedFrames = listOf(1, 2, 3, 6),
            ),
        )
        val bitmap = Bitmap.createBitmap(288, 288, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val canvas = Canvas(bitmap)
        val paint = Paint()
        crop.regions(config.boxesWithInternalIndex()).forEach { box ->
            paint.color = when (box.frameIndex) {
                0 -> Color.BLACK
                1 -> Color.GREEN
                2 -> Color.BLUE
                3 -> Color.CYAN
                5 -> Color.MAGENTA
                6 -> Color.RED
                8 -> Color.YELLOW
                else -> Color.GRAY
            }
            canvas.drawRect(box.x.toFloat(), box.y.toFloat(), (box.x + box.width).toFloat(),
                (box.y + box.height).toFloat(), paint)
        }
        return SpriteSheetData(bitmap, bitmap.asImageBitmap(), config, SpriteSheetSelection(config, false, null), false)
    }

    private fun awaitMouth(color: Int) {
        compose.waitUntil(timeoutMillis = 10_000) {
            val image = compose.onNodeWithTag("spriteDisplayPreviewAvatar").captureToImage().asAndroidBitmap()
            image.getPixel(image.width / 2, image.height * 7 / 11) == color
        }
        val image = compose.onNodeWithTag("spriteDisplayPreviewAvatar").captureToImage().asAndroidBitmap()
        assertEquals(Color.WHITE, image.getPixel(image.width / 2, image.height / 4))
    }
}
