package io.github.ninbyo02.lami.sprite

import io.github.ninbyo02.lami.data.BoxPosition
import io.github.ninbyo02.lami.data.SpriteFaceCrop
import io.github.ninbyo02.lami.data.SpriteFaceOffset
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.normalize
import io.github.ninbyo02.lami.tts.LiveVoiceMouth
import io.github.ninbyo02.lami.tts.LiveVoiceOutput
import io.github.ninbyo02.lami.tts.LiveVoicePlaybackState
import io.github.ninbyo02.lami.ui.components.frameFor
import io.github.ninbyo02.lami.ui.components.frameForPlayback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpriteSheetPersistenceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun legacyRecoveryUsesOnlyUnambiguousApplicationTime() {
        val timestamp = 1_700_000_000_000L
        val older = folder.newFile("current_sprite_sheet_android_test_run_100.png")
        val expected = folder.newFile("current_sprite_sheet_android_test_run_101.png")
        assertTrue(older.setLastModified(timestamp - 60_000))
        assertTrue(expected.setLastModified(timestamp - 100))
        assertEquals(expected, findLegacySpriteOverride(listOf(older, expected), timestamp))
        assertNull(findLegacySpriteOverride(listOf(older, expected), null))
        assertTrue(older.setLastModified(timestamp - 200))
        assertNull(findLegacySpriteOverride(listOf(older, expected), timestamp))
    }

    @Test fun centeredGridMatchesTemplateAndScalesForOtherCanvasSizes() {
        val defaults = SpriteSheetConfig.default3x3()
        val centered = requireNotNull(defaults.centeredGrid(288, 288))
        assertEquals(88, centered.frameWidth)
        assertEquals(BoxPosition(0, 4, 4, 88, 88), centered.boxes.first())
        assertEquals(BoxPosition(8, 196, 196, 88, 88), centered.boxes.last())
        assertTrue(centered.fitsImage(288, 288))
        assertFalse(centered.fitsImage(280, 280))
        val larger = requireNotNull(defaults.centeredGrid(576, 576))
        assertEquals(176, larger.frameWidth)
        assertEquals(BoxPosition(8, 392, 392, 176, 176), larger.boxes.last())
        assertNull(defaults.centeredGrid(2, 288))
    }

    @Test fun faceCropIsRelativeToEachNormalFrameAndOnlyUsedBySmallAvatars() {
        val normal = requireNotNull(SpriteSheetConfig.default3x3().centeredGrid(288, 288))
        val face = SpriteFaceCrop(72, List(9) { SpriteFaceOffset(8, it) })
        val config = normal.copy(faceCrop = face)
        assertTrue(config.fitsImage(288, 288))
        assertEquals(normal.boxes, config.displayBoxes(false))
        assertEquals(BoxPosition(0, 12, 4, 72, 72), config.displayBoxes(true).first())
        assertEquals(BoxPosition(8, 204, 204, 72, 72), config.displayBoxes(true).last())

        val moved = config.copy(boxes = normal.boxes.map { it.copy(x = it.x + 1) })
        assertEquals(13, moved.displayBoxes(true).first().x)
        assertEquals(config, SpriteSheetConfig.fromJson(config.toJson())?.normalize())
    }

    @Test fun faceSizeAndCopiedOffsetsClampToTheNormalFrameBounds() {
        val boxes = listOf(BoxPosition(0, 0, 0, 88, 80), BoxPosition(1, 88, 0, 60, 88))
        val face = SpriteFaceCrop(72, List(2) { SpriteFaceOffset(30, -3) })
        assertFalse(face.fits(boxes))
        val adjusted = face.clampedTo(boxes)
        assertEquals(60, adjusted.sizePx)
        assertEquals(listOf(SpriteFaceOffset(28, 0), SpriteFaceOffset(0, 0)), adjusted.offsets)
        assertTrue(adjusted.fits(boxes))
    }

    @Test fun oldSettingsWithOneBasedFrameNumbersAndNoOptionalFieldsKeepTheirNormalFrames() {
        val json = """{"rows":1,"cols":2,"frameWidth":10,"frameHeight":12,"boxes":[
            {"frameIndex":1,"x":2,"y":3,"width":10,"height":12},
            {"frameIndex":2,"x":20,"y":4,"width":10,"height":12}]}"""
        val config = requireNotNull(SpriteSheetConfig.fromJson(json)).normalize()
        assertEquals(2, config.frameCount)
        assertEquals(listOf(BoxPosition(0, 2, 3, 10, 12), BoxPosition(1, 20, 4, 10, 12)), config.boxes)
        assertNull(config.faceCrop)
        assertNull(config.mouthFrames)
        assertEquals(config.boxes, config.displayBoxes(true))
    }

    @Test fun invalidOptionalFieldsFallBackWithoutDiscardingNormalFrames() {
        val normal = requireNotNull(SpriteSheetConfig.default3x3().centeredGrid(576, 576))
        val invalid = normal.copy(
            faceCrop = SpriteFaceCrop(200, List(9) { SpriteFaceOffset(0, 0) }),
            mouthFrames = SpriteMouthFrames(0, 9, -1),
        )
        assertFalse(invalid.fitsImage(576, 576))
        assertEquals(normal, invalid.normalize())
    }

    @Test fun mouthFramesPreserveTheBundledMappingAndAllowUserSelectedPoses() {
        val normal = SpriteSheetConfig.default3x3()
        assertEquals(SpriteMouthFrames(0, 1, 6), normal.effectiveMouthFrames(false))
        assertNull(normal.effectiveMouthFrames(true))
        val custom = SpriteMouthFrames(3, 5, 8)
        val config = normal.copy(mouthFrames = custom)
        assertEquals(config, SpriteSheetConfig.fromJson(config.toJson())?.normalize())
        val mapping = requireNotNull(config.effectiveMouthFrames(true))
        assertEquals(3, mapping.frameFor(LiveVoiceMouth.CLOSED))
        assertEquals(5, mapping.frameFor(LiveVoiceMouth.SMALL))
        assertEquals(8, mapping.frameFor(LiveVoiceMouth.OPEN))
    }

    @Test fun measuredBundledMouthDefaultsKeepExistingUserFrameSelection() {
        val normal = SpriteSheetConfig.default3x3()
        val upgraded = normal.withBundledMouthDefaults()
        assertEquals(SpriteMouthMode.REGION, upgraded.effectiveMouthMode(false))
        assertEquals(SpriteMouthFrames(0, 1, 2), upgraded.effectiveMouthFrames(false))
        assertEquals(BoxPosition(0, 41, 56, 14, 14), upgraded.mouthCrop?.regions(upgraded.boxes)?.first())
        assertEquals(BoxPosition(8, 232, 247, 14, 14), upgraded.mouthCrop?.regions(upgraded.boxes)?.last())
        val existing = normal.copy(mouthFrames = SpriteMouthFrames(3, 5, 8))
        assertEquals(existing.mouthFrames, existing.withBundledMouthDefaults().mouthFrames)
        val explicitMode = normal.copy(mouthMode = SpriteMouthMode.STATE_ANIMATION)
        assertEquals(explicitMode, explicitMode.withBundledMouthDefaults())
        assertNull(explicitMode.effectiveMouthFrames(false))
        val otherGeometry = requireNotNull(normal.centeredGrid(288, 288))
        assertEquals(otherGeometry, otherGeometry.withBundledMouthDefaults())
        assertNull(upgraded.centeredGrid(576, 576)?.mouthCrop)
        assertNull(upgraded.centeredGrid(576, 576)?.mouthFrames)
    }

    @Test fun mouthCropKeepsAbsolutePixelsWhenNormalGeometryMoves() {
        val normal = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
        val crop = requireNotNull(normal.mouthCrop)
        val moved = normal.boxes.map { it.copy(x = it.x + 3, y = it.y + 2) }
        val rebased = crop.rebased(normal.boxes, moved)
        assertEquals(crop.regions(normal.boxes), rebased.regions(moved))
        assertTrue(rebased.fits(moved))
        val tooSmall = moved.map { it.copy(height = 50) }
        assertFalse(rebased.fits(tooSmall))
        val repaired = rebased.resized(14, 14, tooSmall)
        assertTrue(repaired.fits(tooSmall))
        val invalid = normal.copy(mouthCrop = crop.copy(widthPx = 100))
        assertFalse(invalid.fitsImage(288, 288))
        assertEquals(SpriteMouthMode.STATE_ANIMATION, invalid.normalize().mouthMode)
        assertEquals(normal.boxes, invalid.normalize().boxes)
    }

    @Test fun mouthModeRoundTripAndFaceBoundsAreIndependent() {
        val normal = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
        val cutOff = normal.copy(faceCrop = SpriteFaceCrop(40, List(9) { SpriteFaceOffset(10, 0) }))
        assertTrue(cutOff.fitsImage(288, 288))
        assertEquals((0..8).toList(), cutOff.mouthOutsideFaceFrames())
        val disabled = cutOff.copy(mouthMode = SpriteMouthMode.STATE_ANIMATION)
        val restored = requireNotNull(SpriteSheetConfig.fromJson(disabled.toJson())).normalize()
        assertEquals(disabled, restored)
        assertNull(restored.effectiveMouthFrames(true))
        assertEquals(cutOff.mouthCrop, restored.mouthCrop)
        assertEquals(SpriteMouthMode.FULL_FRAME, normal.copy(mouthMode = SpriteMouthMode.FULL_FRAME).effectiveMouthMode(true))
    }

    @Test fun playbackMouthClosesDuringPauseAndDisappearsAfterOutputStops() {
        val frames = SpriteMouthFrames(0, 1, 2)
        assertNull(frames.frameForPlayback(LiveVoicePlaybackState(), true))
        val speaking = LiveVoicePlaybackState(output = LiveVoiceOutput.PCM_REPLY, mouth = LiveVoiceMouth.OPEN)
        assertEquals(2, frames.frameForPlayback(speaking, true))
        assertEquals(0, frames.frameForPlayback(speaking.copy(isSentencePause = true), true))
        assertEquals(0, frames.frameForPlayback(speaking, false))
        assertEquals(1, frames.frameForPlayback(speaking.copy(output = LiveVoiceOutput.ANDROID_REPLY, mouth = LiveVoiceMouth.SMALL), true))
    }
}
