package io.github.ninbyo02.lami.ui.screens.settings

import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteVowelFrames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpriteDisplayPreviewTest {
    private val frames = SpriteMouthFrames(
        closed = 0,
        small = 1,
        open = 2,
        vowelFrames = SpriteVowelFrames(6, 1, 3, 2, 5),
        permittedFrames = listOf(1, 2, 3, 6),
    )

    @Test fun regionPreviewUsesOnlyRegisteredVowelsOnPermittedFrames() {
        val mode = SpriteMouthMode.REGION
        assertEquals(6, SpritePreviewMouthPose.A.frameForDisplay(frames, mode, 1, true))
        assertEquals(1, SpritePreviewMouthPose.I.frameForDisplay(frames, mode, 1, true))
        assertEquals(3, SpritePreviewMouthPose.U.frameForDisplay(frames, mode, 1, true))
        assertEquals(2, SpritePreviewMouthPose.E.frameForDisplay(frames, mode, 1, true))
        assertEquals(5, SpritePreviewMouthPose.O.frameForDisplay(frames, mode, 1, true))
        assertNull(SpritePreviewMouthPose.A.frameForDisplay(frames, mode, 0, true))
        assertNull(SpritePreviewMouthPose.A.frameForDisplay(frames, mode, 1, false))
        assertNull(SpritePreviewMouthPose.A.frameForDisplay(frames.copy(vowelFrames = null), mode, 1, true))
        assertNull(SpritePreviewMouthPose.A.frameForDisplay(frames.copy(requiresCropReview = true), mode, 1, true))
        assertNull(SpritePreviewMouthPose.Original.frameForDisplay(frames, mode, 1, true))
        assertNull(SpritePreviewMouthPose.Open.frameForDisplay(frames, mode, 1, true))
    }

    @Test fun wholeFramePreviewKeepsItsLegacyMouthLevelSelection() {
        val mode = SpriteMouthMode.FULL_FRAME
        assertEquals(0, SpritePreviewMouthPose.Closed.frameForDisplay(frames, mode, 0, false))
        assertEquals(1, SpritePreviewMouthPose.Small.frameForDisplay(frames, mode, 0, false))
        assertEquals(2, SpritePreviewMouthPose.Open.frameForDisplay(frames, mode, 0, false))
        assertNull(SpritePreviewMouthPose.A.frameForDisplay(frames, mode, 1, true))
        assertNull(SpritePreviewMouthPose.Open.frameForDisplay(frames, SpriteMouthMode.STATE_ANIMATION, 1, true))
    }
}
