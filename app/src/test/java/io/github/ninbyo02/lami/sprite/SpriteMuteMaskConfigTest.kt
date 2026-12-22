package io.github.ninbyo02.lami.sprite

import io.github.ninbyo02.lami.data.SpriteFaceOffset
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteMuteMaskColor
import io.github.ninbyo02.lami.data.SpriteMuteMaskConfig
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.boxesWithInternalIndex
import io.github.ninbyo02.lami.data.muteMaskMouthCrop
import io.github.ninbyo02.lami.data.muteMaskRegions
import io.github.ninbyo02.lami.data.normalize
import org.junit.Assert.*
import org.junit.Test

class SpriteMuteMaskConfigTest {
    @Test fun bundledMaskReproducesTheApprovedNinePlacementsWithSharedMouthCrop() {
        val config = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
        val expected = listOf(28 to 54, 28 to 55, 27 to 54, 27 to 51, 27 to 53,
            27 to 52, 27 to 54, 27 to 53, 27 to 53)
        val regions = config.muteMaskRegions(isOverride = false)
        assertEquals(9, regions.size)
        for ((box, region) in config.boxesWithInternalIndex().zip(regions)) {
            assertEquals(expected[box.frameIndex], (region.x - box.x) to (region.y - box.y))
            assertEquals(32, region.width)
            assertEquals(17, region.height)
        }
    }

    @Test fun importedSheetUsesItsOwnMouthScaleAndPositionCorrections() {
        val crop = SpriteMouthCrop(24, 30, List(9) { SpriteFaceOffset(74, 102) })
        val settings = SpriteMuteMaskConfig(color = SpriteMuteMaskColor.BLACK, offsetX = 3, offsetY = -2)
            .withFrameOffset(2, 9, SpriteFaceOffset(-2, 4))
        val config = requireNotNull(SpriteSheetConfig.default3x3().centeredGrid(576, 576))
            .copy(mouthCrop = crop, muteMask = settings, mouthMode = SpriteMouthMode.STATE_ANIMATION)
        val regions = config.muteMaskRegions(isOverride = true)
        for ((box, region) in config.boxes.zip(regions)) {
            assertEquals(64, region.width)
            assertEquals(34, region.height)
            assertEquals(if (box.frameIndex == 2) 55 else 57, region.x - box.x)
            assertEquals(if (box.frameIndex == 2) 107 else 103, region.y - box.y)
        }
        assertEquals(SpriteMouthMode.STATE_ANIMATION, config.effectiveMouthMode(true))
        assertEquals(config, SpriteSheetConfig.fromJson(config.toJson())?.normalize())
        assertNull(config.centeredGrid(288, 288)?.muteMask)
    }

    @Test fun olderCustomSheetsCanUseSuggestedMouthWithoutChangingAnimationMode() {
        val config = requireNotNull(SpriteSheetConfig.default3x3().centeredGrid(288, 288))
        assertNull(config.muteMask)
        assertNull(config.mouthCrop)
        assertNotNull(config.muteMaskMouthCrop())
        assertEquals(9, config.muteMaskRegions(isOverride = true).size)
        assertEquals(SpriteMouthMode.STATE_ANIMATION, config.effectiveMouthMode(true))
        assertNull(SpriteSheetConfig.fromJson(config.toJson())?.muteMask)
    }

    @Test fun invalidMaskSettingsDoNotDiscardTheExistingSpriteConfiguration() {
        val config = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
        val malformed = config.copy(muteMask = SpriteMuteMaskConfig(
            color = null, scalePercent = 0, frameOffsets = listOf(SpriteFaceOffset(3, 4)),
        ))
        assertNotNull(malformed.validate())
        val normalized = malformed.normalize(bundledImage = true)
        assertEquals(config.boxes, normalized.boxes)
        assertEquals(config.mouthCrop, normalized.mouthCrop)
        assertEquals(SpriteMuteMaskConfig(), normalized.muteMask)
        assertNull(normalized.validate())
    }
}
