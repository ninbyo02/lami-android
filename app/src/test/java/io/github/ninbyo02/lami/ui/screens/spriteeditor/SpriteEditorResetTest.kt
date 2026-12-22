package io.github.ninbyo02.lami.ui.screens.spriteeditor

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.data.SpriteFaceOffset
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.sprite.LamiSpriteSheetRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpriteEditorResetTest {
    @Test
    fun resetsImportedAndSavedSpritesToBundledImageAndLayout() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val bundled = requireNotNull(LamiSpriteSheetRepository.decodeBundledBitmap(context))
        val expected = requireNotNull(BitmapFactory.decodeResource(context.resources, R.drawable.lami_sprite_3x3_288))
        val custom = Bitmap.createBitmap(576, 576, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.MAGENTA)
        }
        val customConfig = requireNotNull(SpriteSheetConfig.default3x3().centeredGrid(576, 576)).copy(
            mouthCrop = SpriteMouthCrop(24, 30, List(9) { SpriteFaceOffset(74, 102) }),
            mouthMode = SpriteMouthMode.REGION,
        )
        val imported = createInitialEditorState(custom, customConfig)
            .withSelection(RectPx.of(500, 500, 76, 76))
            .copy(imageSource = "読み込み画像")
        val saved = imported.withSavedSnapshot(imported.bitmap).copy(imageSource = "保存済み下書き")

        for (current in listOf(imported, saved)) {
            val reset = current.resetToBundledSprite(bundled)

            assertEquals(288, reset.bitmap.width)
            assertEquals(288, reset.bitmap.height)
            assertTrue(expected.sameAs(reset.bitmap))
            assertSame(reset.bitmap, reset.imageBitmap.asAndroidBitmap())
            assertNotSame(bundled, reset.bitmap)
            assertEquals(SpriteSheetConfig.default3x3().withBundledMouthDefaults(), reset.sheetConfig)
            assertEquals(SpriteMouthCrop.BUNDLED, reset.sheetConfig?.mouthCrop)
            assertEquals(RectPx.of(212, 212, 76, 76), reset.selection)
            assertEquals("76", reset.widthInput)
            assertEquals("76", reset.heightInput)
            assertEquals("標準ラミィの画像", reset.imageSource)
            assertTrue(custom.sameAs(current.bitmap))
            assertEquals(customConfig, current.sheetConfig)
            assertSame(current.savedSnapshot, reset.savedSnapshot)
        }
    }
}
