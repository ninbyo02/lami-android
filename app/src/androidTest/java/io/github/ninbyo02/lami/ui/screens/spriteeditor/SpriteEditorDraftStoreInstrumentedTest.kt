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
import io.github.ninbyo02.lami.sprite.SpriteImageLimits
import io.github.ninbyo02.lami.sprite.solidSpritePng
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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
            val writer = draftStore(directory)
            assertTrue(writer.save(bitmap, config))
            val restored = requireNotNull(draftStore(directory).load())
            assertEquals(config, restored.config)
            assertTrue(bitmap.sameAs(restored.bitmap))
            assertFalse(restored.applied)
            val invalid = config.copy(mouthCrop = config.mouthCrop?.copy(widthPx = 300))
            assertFalse(writer.save(bitmap, invalid))
            assertEquals(config, draftStore(directory).load()?.config)

            val changed = config.copy(mouthMode = SpriteMouthMode.FULL_FRAME)
            assertTrue(writer.save(bitmap, changed, applied = true))
            val applied = requireNotNull(draftStore(directory).load())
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
            val store = draftStore(directory)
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

    @Test
    fun oversizedAndCorruptLegacyAndArchivedPngsAreRejectedAndCanBeReplaced() = runBlocking {
        val directory = testDirectory()
        try {
            val store = draftStore(directory)
            val legacy = File(directory, "sprite_editor_autosave.png")
            val archive = File(directory, "sprite_editor_autosave.zip")
            for (content in listOf(solidSpritePng(4096, 1025), byteArrayOf(1, 2, 3))) {
                legacy.writeBytes(content)
                assertNull(store.load())
                assertTrue(legacy.exists())
                archive.outputStream().use { output ->
                    ZipOutputStream(output).use { zip ->
                        zip.putNextEntry(ZipEntry("image.png"))
                        zip.write(content)
                        zip.closeEntry()
                    }
                }
                assertNull(store.load())
                assertTrue(archive.exists())
                assertTrue(directory.listFiles().orEmpty().none { it.name.startsWith("sprite-draft-") })
                archive.delete()
            }
            val normal = Bitmap.createBitmap(576, 576, Bitmap.Config.ARGB_8888)
            val tooWide = Bitmap.createBitmap(4097, 9, Bitmap.Config.ARGB_8888)
            try {
                assertTrue(store.save(normal, null))
                assertFalse(store.save(tooWide, null))
                val restored = requireNotNull(store.load())
                assertTrue(normal.sameAs(restored.bitmap))
                restored.bitmap.recycle()
            } finally {
                normal.recycle()
                tooWide.recycle()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun oversizedZipConfigurationIsRejectedWithoutKeepingTheDecodedImage() = runBlocking {
        val directory = testDirectory()
        try {
            val store = draftStore(directory)
            ZipOutputStream(File(directory, "sprite_editor_autosave.zip").outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("image.png"))
                zip.write(solidSpritePng(288, 288))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("config.json"))
                val block = ByteArray(8192)
                repeat(129) { zip.write(block) }
                zip.closeEntry()
            }
            assertNull(store.load())
            assertTrue(directory.listFiles().orEmpty().none { it.name.startsWith("sprite-draft-") })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun zipPngEntryCannotExpandBeyondTheEncodedByteLimit() = runBlocking {
        val directory = testDirectory()
        try {
            val limits = SpriteImageLimits.forDevice(InstrumentationRegistry.getInstrumentation().targetContext)
            val store = SpriteEditorDraftStore(directory, limits)
            ZipOutputStream(File(directory, "sprite_editor_autosave.zip").outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("image.png"))
                zip.write(solidSpritePng(288, 288))
                val block = ByteArray(8192)
                repeat(((limits.maxPixels * 8L + 1024 * 1024) / block.size).toInt() + 1) { zip.write(block) }
                zip.closeEntry()
            }
            assertNull(store.load())
            assertTrue(directory.listFiles().orEmpty().none { it.name.startsWith("sprite-draft-") })
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun draftStore(directory: File): SpriteEditorDraftStore = SpriteEditorDraftStore(
        directory, SpriteImageLimits.forDevice(InstrumentationRegistry.getInstrumentation().targetContext),
    )

    private fun testDirectory(): File {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        return File(cache, "sprite-draft-test-${System.nanoTime()}").apply { check(mkdirs()) }
    }
}
