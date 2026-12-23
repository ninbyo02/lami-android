package io.github.ninbyo02.lami.sprite

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.SpriteFaceCrop
import io.github.ninbyo02.lami.data.SpriteFaceOffset
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

class LamiSpriteSheetRepositoryOverrideTest {
    @Test
    fun currentSpriteSheetOverrideFile_usesAndroidTestFileDuringInstrumentation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val overrideFile = currentSpriteSheetOverrideFile(context)

        assertTrue(overrideFile.name.contains("android_test"))
    }

    @Test
    fun loadLamiSpriteSheet_overrideEnabledAndFileExists_readsOverridePng() {
        runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = SettingsPreferences(context)
        val overrideFile = currentSpriteSheetOverrideFile(context)
        overrideFile.parentFile?.mkdirs()
        settings.clearAllPreferencesForTest()

        // 3x3 のセル計算が成立する最小サイズのPNGを保存する
        val overrideBitmap = Bitmap.createBitmap(9, 9, Bitmap.Config.ARGB_8888)
        FileOutputStream(overrideFile).use { output ->
            overrideBitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        }

        settings.saveSpriteCurrentSheetOverrideEnabled(enabled = true)
        val result = LamiSpriteSheetRepository.loadLamiSpriteSheet(context, forceReload = true)
        val data = (result as SpriteSheetLoadResult.Success).data

        assertEquals(9, data.bitmap.width)
        assertEquals(9, data.bitmap.height)

        overrideFile.delete()
        }
    }

    @Test
    fun loadLamiSpriteSheet_overrideEnabledButFileMissing_fallsBackToDrawable() {
        runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = SettingsPreferences(context)
        val overrideFile = currentSpriteSheetOverrideFile(context)
        settings.clearAllPreferencesForTest()
        if (overrideFile.exists()) {
            overrideFile.delete()
        }

        settings.saveSpriteCurrentSheetOverrideEnabled(enabled = true)
        val result = LamiSpriteSheetRepository.loadLamiSpriteSheet(context, forceReload = true)
        val data = (result as SpriteSheetLoadResult.Success).data

        val expected = BitmapFactory.decodeResource(context.resources, R.drawable.lami_sprite_3x3_288)
        assertTrue(expected != null)
        assertEquals(expected!!.width, data.bitmap.width)
        assertEquals(expected.height, data.bitmap.height)
        }
    }

    @Test
    fun applyAndReloadKeepImageAndMatchingFrameConfiguration() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = SettingsPreferences(context)
        settings.clearAllPreferencesForTest()
        val target = currentSpriteSheetOverrideFile(context)
        try {
            val image = Bitmap.createBitmap(576, 576, Bitmap.Config.ARGB_8888)
            image.eraseColor(android.graphics.Color.MAGENTA)
            val config = requireNotNull(SpriteSheetConfig.default3x3().centeredGrid(576, 576)).copy(
                faceCrop = SpriteFaceCrop(144, List(9) { SpriteFaceOffset(16, it) }),
                mouthFrames = SpriteMouthFrames(2, 4, 8, permittedFrames = listOf(1, 3, 6)),
                mouthMode = SpriteMouthMode.REGION,
                mouthCrop = SpriteMouthCrop(28, 28, List(9) { SpriteFaceOffset(72, 96) }),
            )
            val data = LamiSpriteSheetRepository.applyOverride(
                context, image, config, settings.spriteSheetSelection.first(),
            ).getOrThrow()
            val migrated = config.copy(faceCrop = null)
            assertEquals(migrated, data.config)
            assertTrue(target.isFile)
            val restored = (LamiSpriteSheetRepository.reload(context) as SpriteSheetLoadResult.Success).data
            assertTrue(restored.isOverride)
            assertEquals(migrated, restored.config)
            assertTrue(image.sameAs(restored.bitmap))

            val adjusted = migrated.copy(mouthCrop = config.mouthCrop?.resized(26, 28, config.boxes))
            LamiSpriteSheetRepository.saveConfig(context, adjusted, restored.selection)
            val saved = (LamiSpriteSheetRepository.reload(context) as SpriteSheetLoadResult.Success).data
            assertEquals(adjusted, saved.config)
            assertTrue(image.sameAs(saved.bitmap))

            val invalid = LamiSpriteSheetRepository.applyOverride(
                context, Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888), adjusted, saved.selection,
            )
            assertTrue(invalid.isFailure)
            assertEquals(saved.selection, settings.spriteSheetSelection.first())
            assertTrue(image.sameAs((LamiSpriteSheetRepository.reload(context) as SpriteSheetLoadResult.Success).data.bitmap))

            val pending = File(target.parentFile, "${target.nameWithoutExtension}.pending-${requireNotNull(restored.selection.updatedAt)}.png")
            assertTrue(target.renameTo(pending))
            val recovered = (LamiSpriteSheetRepository.reload(context) as SpriteSheetLoadResult.Success).data
            assertEquals(adjusted, recovered.config)
            assertTrue(image.sameAs(recovered.bitmap))
            assertTrue(target.isFile)
        } finally {
            target.delete()
            settings.clearAllPreferencesForTest()
            LamiSpriteSheetRepository.reload(context)
        }
    }

    @Test
    fun oversizedOverridesAndPendingFilesFallBackWithoutReplacingSavedData() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = SettingsPreferences(context)
        val target = currentSpriteSheetOverrideFile(context)
        target.parentFile?.mkdirs()
        settings.clearAllPreferencesForTest()
        settings.saveSpriteCurrentSheetOverrideEnabled(true)
        val selection = settings.spriteSheetSelection.first()
        val pending = File(target.parentFile, "${target.nameWithoutExtension}.pending-${requireNotNull(selection.updatedAt)}.png")
        try {
            val oversized = solidSpritePng(4096, 1025)
            val normal = solidSpritePng(288, 288)
            for (content in listOf(oversized, byteArrayOf(1, 2, 3))) {
                target.writeBytes(content)
                var data = (LamiSpriteSheetRepository.reload(context) as SpriteSheetLoadResult.Success).data
                assertFalse(data.isOverride)
                assertTrue(data.requestedOverrideMissing)
                assertEquals(288, data.bitmap.width)
                assertTrue(content.contentEquals(target.readBytes()))

                target.writeBytes(normal)
                pending.writeBytes(content)
                data = (LamiSpriteSheetRepository.reload(context) as SpriteSheetLoadResult.Success).data
                assertTrue(data.requestedOverrideMissing)
                assertTrue(normal.contentEquals(target.readBytes()))
                assertTrue(content.contentEquals(pending.readBytes()))
                assertEquals(selection, settings.spriteSheetSelection.first())
                pending.delete()
            }
            val restored = (LamiSpriteSheetRepository.reload(context) as SpriteSheetLoadResult.Success).data
            assertTrue(restored.isOverride)
            val tooWide = Bitmap.createBitmap(4097, 9, Bitmap.Config.ARGB_8888)
            try {
                val config = requireNotNull(SpriteSheetConfig.default3x3().centeredGrid(tooWide.width, tooWide.height))
                val result = LamiSpriteSheetRepository.applyOverride(context, tooWide, config, selection)
                assertTrue(result.exceptionOrNull() is SpriteImageSizeException)
                assertTrue(normal.contentEquals(target.readBytes()))
                assertEquals(selection, settings.spriteSheetSelection.first())
            } finally {
                tooWide.recycle()
            }
        } finally {
            pending.delete()
            target.delete()
            settings.clearAllPreferencesForTest()
            LamiSpriteSheetRepository.reload(context)
        }
    }

    private fun currentSpriteSheetOverrideFile(context: android.content.Context): File {
        return resolveCurrentSpriteSheetOverrideFile(context)
    }
}
