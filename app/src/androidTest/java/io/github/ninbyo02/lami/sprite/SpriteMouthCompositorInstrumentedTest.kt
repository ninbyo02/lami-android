package io.github.ninbyo02.lami.sprite

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.data.BoxPosition
import io.github.ninbyo02.lami.data.SpriteFaceOffset
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpriteMouthCompositorInstrumentedTest {
    @Test
    fun bundledFramesReplaceOnlyTheMeasuredMouthRegionForAll81Combinations() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sheet = BitmapFactory.decodeResource(context.resources, R.drawable.lami_sprite_3x3_288)
        val config = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
        val crop = requireNotNull(config.mouthCrop)
        val normal = config.boxes
        val mouths = crop.regions(normal)
        val compositor = requireNotNull(SpriteMouthCompositor.create(sheet, config))
        val original = IntArray(sheet.width * sheet.height)
        sheet.getPixels(original, 0, sheet.width, 0, 0, sheet.width, sheet.height)

        for (base in normal) {
            val target = crop.offsets[base.frameIndex]
            for (source in mouths) {
                val result = requireNotNull(compositor.compose(SpriteMouthFrameKey(base.frameIndex, source.frameIndex)))
                val pixels = IntArray(base.width * base.height)
                result.getPixels(pixels, 0, base.width, 0, 0, base.width, base.height)
                for (y in 0 until base.height) {
                    for (x in 0 until base.width) {
                        val expected = if (x in target.x until target.x + crop.widthPx &&
                            y in target.y until target.y + crop.heightPx
                        ) {
                            original[(source.y + y - target.y) * sheet.width + source.x + x - target.x]
                        } else {
                            original[(base.y + y) * sheet.width + base.x + x]
                        }
                        assertEquals("Base ${base.frameIndex}, mouth ${source.frameIndex}, pixel $x,$y", expected, pixels[y * base.width + x])
                    }
                }
                result.recycle()
            }
        }
        sheet.recycle()
    }

    @Test
    fun transparentMouthPixelsReplaceTheOldPixelsAndLeaveTheSourceIntact() {
        val sheet = Bitmap.createBitmap(8, 4, Bitmap.Config.ARGB_8888)
        sheet.eraseColor(Color.WHITE)
        sheet.setPixel(1, 1, Color.BLACK)
        sheet.setPixel(5, 1, Color.TRANSPARENT)
        sheet.setPixel(6, 1, Color.argb(128, 60, 100, 140))
        val config = SpriteSheetConfig(
            1, 2, 4, 4,
            listOf(BoxPosition(0, 0, 0, 4, 4), BoxPosition(1, 4, 0, 4, 4)),
            mouthMode = SpriteMouthMode.REGION,
            mouthCrop = SpriteMouthCrop(2, 2, List(2) { SpriteFaceOffset(1, 1) }),
        )
        val compositor = requireNotNull(SpriteMouthCompositor.create(sheet, config))
        val result = requireNotNull(compositor.compose(SpriteMouthFrameKey(0, 1)))
        assertEquals(Color.TRANSPARENT, result.getPixel(1, 1))
        assertEquals(sheet.getPixel(6, 1), result.getPixel(2, 1))
        assertEquals(Color.WHITE, result.getPixel(0, 0))
        assertEquals(Color.BLACK, sheet.getPixel(1, 1))
        assertTrue(config.fitsImage(sheet.width, sheet.height))
        result.recycle()
        sheet.recycle()
    }

    @Test
    fun largeCacheLoadsOnlyRequestedCombinationsWithinItsByteBudget() = runBlocking {
        val sheet = Bitmap.createBitmap(8, 4, Bitmap.Config.ARGB_8888)
        val config = SpriteSheetConfig(
            1, 2, 4, 4,
            listOf(BoxPosition(0, 0, 0, 4, 4), BoxPosition(1, 4, 0, 4, 4)),
            mouthCrop = SpriteMouthCrop(2, 2, List(2) { SpriteFaceOffset(1, 1) }),
        )
        val cache = SpriteMouthCompositionCache(requireNotNull(SpriteMouthCompositor.create(sheet, config)), budgetBytes = 64)
        cache.prepare(listOf(0, 1))
        assertTrue(cache.images.value.isEmpty())
        val first = SpriteMouthFrameKey(0, 1)
        val second = SpriteMouthFrameKey(1, 0)
        cache.load(first)
        assertEquals(setOf(first), cache.images.value.keys)
        cache.load(second)
        assertEquals(setOf(second), cache.images.value.keys)
        assertEquals(64L, cache.images.value.values.sumOf { it.asAndroidBitmap().allocationByteCount.toLong() })
    }

    @Test
    fun repeatedLargeFrameLoadsRespectTheActualDeviceBudget() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val budget = SpriteImageLimits.forDevice(context).mouthCacheBytes
        val sheet = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888)
        val config = SpriteSheetConfig(
            2, 1, 1024, 512,
            listOf(BoxPosition(0, 0, 0, 1024, 512), BoxPosition(1, 0, 512, 1024, 512)),
            mouthCrop = SpriteMouthCrop(2, 2, List(2) { SpriteFaceOffset(1, 1) }),
        )
        try {
            val cache = SpriteMouthCompositionCache(requireNotNull(SpriteMouthCompositor.create(sheet, config)), budget)
            var peakBytes = 0L
            cache.prepare(listOf(0, 1))
            val keys = (0..1).flatMap { base -> (0..1).map { mouth -> SpriteMouthFrameKey(base, mouth) } }
            repeat(4) {
                for (key in keys) {
                    cache.load(key)
                    assertTrue(cache.images.value.containsKey(key))
                    val bytes = cache.images.value.values.sumOf { it.asAndroidBitmap().allocationByteCount.toLong() }
                    assertTrue("Retained cache exceeded $budget bytes: $bytes", bytes <= budget)
                    peakBytes = maxOf(peakBytes, bytes)
                }
            }
            Log.i("SpriteMemoryTest", "peak retained mouth cache=$peakBytes bytes, budget=$budget bytes")
        } finally {
            sheet.recycle()
        }
    }

    @Test
    fun frameLargerThanBudgetIsRejectedBeforeCompositionAndDoesNotEvictSmallerFrames() = runBlocking {
        val sheet = Bitmap.createBitmap(12, 4, Bitmap.Config.ARGB_8888)
        val config = SpriteSheetConfig(
            1, 2, 4, 4,
            listOf(BoxPosition(0, 0, 0, 4, 4), BoxPosition(1, 4, 0, 8, 4)),
            mouthCrop = SpriteMouthCrop(2, 2, List(2) { SpriteFaceOffset(1, 1) }),
        )
        val compositor = requireNotNull(SpriteMouthCompositor.create(sheet, config))
        val cache = SpriteMouthCompositionCache(compositor, budgetBytes = 64)
        val small = SpriteMouthFrameKey(0, 1)
        val oversized = SpriteMouthFrameKey(1, 0)
        assertNull(compositor.compose(oversized, maxBytes = 64))
        cache.load(small)
        repeat(3) { cache.load(oversized) }
        cache.prepare(listOf(0, 1))
        assertEquals(setOf(small), cache.images.value.keys)
        assertEquals(64L, cache.images.value.values.sumOf { it.asAndroidBitmap().allocationByteCount.toLong() })
        sheet.recycle()
    }
}
