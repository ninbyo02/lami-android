package io.github.ninbyo02.lami.sprite

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import io.github.ninbyo02.lami.data.BoxPosition
import io.github.ninbyo02.lami.data.JapaneseVowel
import io.github.ninbyo02.lami.data.SpriteFaceCrop
import io.github.ninbyo02.lami.data.SpriteFaceOffset
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.SpriteVowelFrames
import io.github.ninbyo02.lami.data.normalize
import io.github.ninbyo02.lami.tts.LiveVoiceMouth
import io.github.ninbyo02.lami.tts.LiveVoiceOutput
import io.github.ninbyo02.lami.tts.LiveVoicePlaybackState
import io.github.ninbyo02.lami.ui.components.frameFor
import io.github.ninbyo02.lami.ui.components.frameForPlayback
import io.github.ninbyo02.lami.ui.components.LamiSpriteStatus
import io.github.ninbyo02.lami.ui.components.DEFAULT_MOUTH_REPLACEMENT_STATUSES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test fun legacyFaceCropIsIgnoredForAllDisplayTargetsAndRemovedFromSavedSettings() {
        val normal = requireNotNull(SpriteSheetConfig.default3x3().centeredGrid(288, 288))
        val face = SpriteFaceCrop(72, List(9) { SpriteFaceOffset(8, it) })
        val config = normal.copy(faceCrop = face)
        assertTrue(config.fitsImage(288, 288))
        assertEquals(normal.boxes, config.displayBoxes(false))
        assertEquals(normal.boxes, config.displayBoxes(true))

        val moved = config.copy(boxes = normal.boxes.map { it.copy(x = it.x + 1) })
        assertEquals(5, moved.displayBoxes(true).first().x)
        val oldJson = Gson().toJson(config)
        assertTrue(oldJson.contains("\"faceCrop\""))
        val loaded = requireNotNull(SpriteSheetConfig.fromJson(oldJson))
        assertEquals(face, loaded.faceCrop)
        assertEquals(normal, loaded.normalize())
        assertFalse(loaded.toJson().contains("\"faceCrop\""))
    }

    @Test fun invalidLegacyFaceCropDoesNotAffectValidNormalAndMouthFrames() {
        val normal = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
        val legacy = normal.copy(faceCrop = SpriteFaceCrop(200, List(9) { SpriteFaceOffset(30, -3) }))
        assertTrue(legacy.fitsImage(288, 288))
        assertEquals(normal, legacy.normalize())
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

    @Test fun malformedJsonDoesNotProduceAConfig() {
        val valid = singleFrameJson().toString()
        val invalidInputs = listOf("{", "[]", valid + "{}", valid.replace("\"rows\":", "rows:"))
        invalidInputs.forEach { json -> assertNull(json, SpriteSheetConfig.fromJson(json)) }
    }

    @Test fun missingAndInvalidRequiredGeometryDoesNotProduceAConfig() {
        val invalidInputs = listOf(
            singleFrameJson().apply { remove("frameWidth") },
            singleFrameJson().apply { add("boxes", JsonNull.INSTANCE) },
            singleFrameJson().apply { getAsJsonArray("boxes").set(0, JsonNull.INSTANCE) },
            singleFrameJson().apply { getAsJsonArray("boxes")[0].asJsonObject.remove("x") },
            singleFrameJson().apply { getAsJsonArray("boxes")[0].asJsonObject.add("y", JsonNull.INSTANCE) },
            singleFrameJson().apply { getAsJsonArray("boxes")[0].asJsonObject.addProperty("width", 4.5) },
            singleFrameJson().apply {
                addProperty("rows", Int.MAX_VALUE)
                addProperty("cols", Int.MAX_VALUE)
            },
        )
        invalidInputs.forEach { json -> assertNull(json.toString(), SpriteSheetConfig.fromJson(json.toString())) }
    }

    @Test fun storedFrameCountDoesNotOverrideTheGrid() {
        val json = singleFrameJson().apply { addProperty("frameCount", 99) }
        val config = requireNotNull(SpriteSheetConfig.fromJson(json.toString()))
        assertEquals(1, config.frameCount)
        assertEquals(listOf(BoxPosition(0, 0, 0, 8, 12)), config.normalize().boxes)
    }

    @Test fun incompleteMouthCropFallsBackWithoutLosingTheSavedGeometry() {
        val json = singleFrameJson().apply {
            addProperty("mouthMode", "region")
            add("mouthCrop", JsonObject().apply {
                addProperty("widthPx", 4)
                addProperty("heightPx", 4)
                add("offsets", JsonArray().apply { add(JsonNull.INSTANCE) })
            })
        }
        val config = requireNotNull(SpriteSheetConfig.fromJson(json.toString())).normalize()
        assertEquals(listOf(BoxPosition(0, 0, 0, 8, 12)), config.boxes)
        assertNull(config.mouthCrop)
        assertEquals(SpriteMouthMode.STATE_ANIMATION, config.mouthMode)
    }

    private fun singleFrameJson() = Gson().toJsonTree(
        SpriteSheetConfig(1, 1, 8, 12, listOf(BoxPosition(0, 0, 0, 8, 12))),
    ).asJsonObject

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
        assertEquals(SpriteMouthFrames(0, 1, 2, permittedFrames = listOf(1, 2, 3, 6)), upgraded.effectiveMouthFrames(false))
        assertEquals(BoxPosition(0, 41, 54, 12, 15), upgraded.mouthCrop?.regions(upgraded.boxes)?.first())
        assertEquals(BoxPosition(8, 233, 246, 12, 15), upgraded.mouthCrop?.regions(upgraded.boxes)?.last())
        val existing = normal.copy(mouthFrames = SpriteMouthFrames(3, 5, 8))
        assertEquals(existing.mouthFrames?.withPermissionDefaults(false, 9), existing.withBundledMouthDefaults().mouthFrames)
        val customFrames = existing.mouthFrames?.withPermissionDefaults(true, 9)
        assertEquals(emptyList<Int>(), customFrames?.permittedFrames)
        assertEquals(customFrames, existing.copy(mouthFrames = customFrames).withBundledMouthDefaults().mouthFrames)
        val explicitMode = normal.copy(mouthMode = SpriteMouthMode.STATE_ANIMATION)
        assertEquals(explicitMode, explicitMode.withBundledMouthDefaults())
        assertNull(explicitMode.effectiveMouthFrames(false))
        val otherGeometry = requireNotNull(normal.centeredGrid(288, 288))
        assertEquals(otherGeometry, otherGeometry.withBundledMouthDefaults())
        assertNull(upgraded.centeredGrid(576, 576)?.mouthCrop)
        assertNull(upgraded.centeredGrid(576, 576)?.mouthFrames)
    }

    @Test fun mouthCropPositionAndSizeAreSharedAndFollowNormalGeometry() {
        val normal = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
        val crop = requireNotNull(normal.mouthCrop)
        val moved = normal.boxes.map { it.copy(x = it.x + 3, y = it.y + 2) }
        assertEquals(crop.regions(normal.boxes).map { it.copy(x = it.x + 3, y = it.y + 2) }, crop.regions(moved))
        assertTrue(crop.fits(moved))
        val adjusted = crop.move(38, 52, moved).resized(13, 16, moved)
        assertEquals(List(9) { SpriteFaceOffset(38, 52) }, adjusted.offsets)
        assertEquals(13, adjusted.widthPx)
        assertEquals(16, adjusted.heightPx)
        val tooSmall = moved.map { it.copy(height = 50) }
        assertFalse(adjusted.fits(tooSmall))
        val repaired = adjusted.clampedTo(tooSmall)
        assertEquals(List(9) { SpriteFaceOffset(38, 34) }, repaired.offsets)
        assertTrue(repaired.fits(tooSmall))
        val invalid = normal.copy(mouthCrop = crop.copy(widthPx = 100))
        assertFalse(invalid.fitsImage(288, 288))
        assertEquals(SpriteMouthMode.STATE_ANIMATION, invalid.normalize().mouthMode)
        assertEquals(normal.boxes, invalid.normalize().boxes)
    }

    @Test fun legacyMouthCropsMigrateToOneSharedRectangle() {
        val normal = SpriteSheetConfig.default3x3()
        val frames = SpriteMouthFrames(0, 1, 2, SpriteVowelFrames(1, 2, 3, 4, 5), vowelSyncEnabled = true)
        val oldBundled = SpriteMouthCrop(14, 14, listOf(
            SpriteFaceOffset(37, 53), SpriteFaceOffset(37, 54), SpriteFaceOffset(36, 53),
            SpriteFaceOffset(36, 50), SpriteFaceOffset(36, 52), SpriteFaceOffset(36, 51),
            SpriteFaceOffset(36, 53), SpriteFaceOffset(36, 52), SpriteFaceOffset(36, 52),
        ))
        val old = normal.copy(mouthMode = SpriteMouthMode.REGION, mouthFrames = frames, mouthCrop = oldBundled)
        val migrated = requireNotNull(SpriteSheetConfig.fromJson(old.toJson())).normalize(bundledImage = true).withBundledMouthDefaults()
        assertEquals(SpriteMouthCrop.BUNDLED, migrated.mouthCrop)
        assertEquals(frames.withPermissionDefaults(false, 9), migrated.mouthFrames)
        val copiedToCustomImage = old.normalize()
        assertEquals(SpriteMouthCrop(15, 18, List(9) { SpriteFaceOffset(36, 50) }), copiedToCustomImage.mouthCrop)
        assertEquals(frames.copy(vowelSyncEnabled = false, requiresCropReview = true), copiedToCustomImage.mouthFrames)

        val custom = old.copy(mouthCrop = SpriteMouthCrop(12, 10, List(9) { SpriteFaceOffset(30 + it, 45 + it) }))
        val repaired = requireNotNull(SpriteSheetConfig.fromJson(custom.toJson())).normalize()
        assertEquals(SpriteMouthCrop(20, 18, List(9) { SpriteFaceOffset(30, 45) }), repaired.mouthCrop)
        assertEquals(frames.copy(vowelSyncEnabled = false, requiresCropReview = true), repaired.mouthFrames)
        assertNull(repaired.effectiveMouthFrames(true)?.activeVowels)
        assertEquals(emptyList<Int>(), repaired.effectiveMouthFrames(true)?.permittedFrames)
        assertTrue(repaired.fitsImage(288, 288))
    }

    @Test fun mouthModeRoundTripIgnoresLegacyFaceBounds() {
        val normal = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
        val cutOff = normal.copy(faceCrop = SpriteFaceCrop(40, List(9) { SpriteFaceOffset(10, 0) }))
        assertTrue(cutOff.fitsImage(288, 288))
        val disabled = cutOff.copy(mouthMode = SpriteMouthMode.STATE_ANIMATION)
        val restored = requireNotNull(SpriteSheetConfig.fromJson(disabled.toJson())).normalize()
        assertEquals(disabled.copy(faceCrop = null), restored)
        assertNull(restored.effectiveMouthFrames(true))
        assertEquals(cutOff.mouthCrop, restored.mouthCrop)
        assertEquals(SpriteMouthMode.FULL_FRAME, normal.copy(mouthMode = SpriteMouthMode.FULL_FRAME).effectiveMouthMode(true))
    }

    @Test fun vowelFramesAreOptionalAndSurviveBothJsonAndModeChanges() {
        val normal = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
        val vowels = SpriteVowelFrames(1, 2, 3, 4, 5)
        val frames = SpriteMouthFrames(0, 7, 8, vowels, vowelSyncEnabled = true, permittedFrames = listOf(1, 3, 6))
        val config = normal.copy(mouthFrames = frames)
        assertEquals(config, SpriteSheetConfig.fromJson(config.toJson())?.normalize())
        val playing = LiveVoicePlaybackState(LiveVoiceOutput.PCM_REPLY, LiveVoiceMouth.OPEN)
        JapaneseVowel.entries.forEachIndexed { index, vowel ->
            assertEquals(index + 1, frames.frameForPlayback(playing.copy(vowel = vowel), true))
        }
        assertNull(frames.frameForPlayback(playing, true))
        assertNull(frames.frameForPlayback(playing.copy(vowel = JapaneseVowel.A,
            isSentencePause = true), true))
        val legacyDisabled = config.copy(mouthFrames = frames.copy(vowelSyncEnabled = false))
        assertEquals(vowels, legacyDisabled.mouthFrames?.vowelFrames)
        assertEquals(1, legacyDisabled.effectiveMouthFrames(false)?.frameForPlayback(playing.copy(
            vowel = JapaneseVowel.A), true))
        val needsReview = config.copy(mouthFrames = frames.copy(requiresCropReview = true))
        assertNull(needsReview.effectiveMouthFrames(false)?.frameForPlayback(playing.copy(vowel = JapaneseVowel.A), true))
        val full = config.copy(mouthMode = SpriteMouthMode.FULL_FRAME)
        assertNull(full.effectiveMouthFrames(false)?.activeVowels)
        assertEquals(vowels, full.mouthFrames?.vowelFrames)
        val invalid = config.copy(mouthFrames = frames.copy(vowelFrames = vowels.copy(e = 9)))
        assertNotNull(invalid.validate())
        assertEquals(SpriteMouthFrames(0, 7, 8, permittedFrames = listOf(1, 3, 6)), invalid.normalize().mouthFrames)
        val invalidPermissions = frames.copy(permittedFrames = listOf(3, 3, -1, 9, 1))
        assertFalse(invalidPermissions.fits(9))
        assertEquals(listOf(1, 3), invalidPermissions.normalized(9)?.permittedFrames)
        assertTrue(frames.permitsReplacement(3))
        assertFalse(frames.permitsReplacement(0))
        assertEquals(listOf(1, 4, 6), frames.withPermission(3, false).withPermission(4, true).permittedFrames)
    }

    @Test fun playbackUsesOriginalMouthDuringPausesOrWhenNoVowelCanBeDetermined() {
        val frames = SpriteMouthFrames(0, 1, 2, SpriteVowelFrames(2, 3, 4, 5, 6), vowelSyncEnabled = true)
        assertNull(frames.frameForPlayback(LiveVoicePlaybackState(), true))
        val speaking = LiveVoicePlaybackState(output = LiveVoiceOutput.PCM_REPLY, mouth = LiveVoiceMouth.OPEN, vowel = JapaneseVowel.A)
        assertEquals(2, frames.frameForPlayback(speaking, true))
        assertNull(frames.frameForPlayback(speaking.copy(vowel = null), true))
        assertNull(frames.frameForPlayback(speaking.copy(isSentencePause = true), true))
        assertNull(frames.frameForPlayback(speaking.copy(mouth = LiveVoiceMouth.CLOSED), true))
        assertNull(frames.frameForPlayback(speaking, false))
        assertEquals(4, frames.frameForPlayback(speaking.copy(output = LiveVoiceOutput.ANDROID_REPLY,
            mouth = LiveVoiceMouth.SMALL, vowel = JapaneseVowel.U), true))
    }

    @Test fun initialVowelReplacementPermissionIncludesFourSpeechStatuses() {
        assertEquals(setOf(LamiSpriteStatus.Speaking, LamiSpriteStatus.TalkShort,
            LamiSpriteStatus.TalkLong, LamiSpriteStatus.TalkCalm),
            DEFAULT_MOUTH_REPLACEMENT_STATUSES)
    }
}
