package io.github.ninbyo02.lami.ui.screens.spriteeditor

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteVowelFrames
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SpriteEditorDraftStoreInstrumentedTest {
    @Test
    fun draftKeepsBitmapAndMouthCoordinatesTogetherAcrossWrites() = runBlocking {
        val directory = testDirectory()
        try {
            val bitmap = Bitmap.createBitmap(288, 288, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.TRANSPARENT)
                setPixel(42, 57, Color.BLACK)
            }
            val config = SpriteSheetConfig.default3x3().withBundledMouthDefaults().let {
                it.copy(
                    mouthFrames = SpriteMouthFrames(1, 4, 8, SpriteVowelFrames(0, 2, 3, 5, 6),
                        vowelSyncEnabled = true, permittedFrames = listOf(1, 2, 3)),
                    mouthCrop = SpriteMouthCrop.BUNDLED.move(38, 53, it.boxes),
                )
            }
            val writer = SpriteEditorDraftStore(directory)
            assertTrue(writer.save(bitmap, config))
            val restored = requireNotNull(SpriteEditorDraftStore(directory).load())
            assertEquals(config, restored.config)
            assertTrue(bitmap.sameAs(restored.bitmap))
            assertFalse(restored.applied)
            val invalid = config.copy(mouthCrop = config.mouthCrop?.copy(widthPx = 300))
            assertFalse(writer.save(bitmap, invalid))
            assertEquals(config, SpriteEditorDraftStore(directory).load()?.config)

            val changed = config.copy(mouthMode = SpriteMouthMode.FULL_FRAME)
            assertTrue(writer.save(bitmap, changed, applied = true))
            val applied = requireNotNull(SpriteEditorDraftStore(directory).load())
            assertEquals(changed, applied.config)
            assertTrue(applied.applied)
            assertTrue(bitmap.sameAs(applied.bitmap))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun legacyPngDraftAndCanvasResizeRemainSupported() = runBlocking {
        val directory = testDirectory()
        try {
            val bitmap = Bitmap.createBitmap(288, 288, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.GREEN)
            }
            File(directory, "sprite_editor_autosave.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            val store = SpriteEditorDraftStore(directory)
            val legacy = requireNotNull(store.load())
            assertTrue(legacy.fromLegacyPng)
            assertNull(legacy.config)
            assertTrue(bitmap.sameAs(legacy.bitmap))

            val config = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
            val state = createInitialEditorState(legacy.bitmap, config)
            assertEquals(config, state.withBitmap(bitmap.copy(Bitmap.Config.ARGB_8888, false)).sheetConfig)
            val resized = state.withBitmap(Bitmap.createBitmap(576, 576, Bitmap.Config.ARGB_8888))
            assertNull(resized.sheetConfig?.mouthCrop)
            assertNull(resized.sheetConfig?.mouthMode)
            assertEquals(config, resized.initialSheetConfig)
            assertTrue(store.save(bitmap, config))
            assertEquals(config, store.load()?.config)
            assertTrue(File(directory, "sprite_editor_autosave.png").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun testDirectory(): File {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        return File(cache, "sprite-draft-test-${System.nanoTime()}").apply { check(mkdirs()) }
    }
}
