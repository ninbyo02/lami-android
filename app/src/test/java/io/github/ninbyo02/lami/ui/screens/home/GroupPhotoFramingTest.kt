package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupPhotoFramingTest {
    private val leftFace = GroupPhotoBox(0.20f, 0.20f, 0.32f, 0.38f)
    private val rightFace = GroupPhotoBox(0.65f, 0.20f, 0.77f, 0.38f)
    private val centered = listOf(leftFace, rightFace)

    @Test
    fun shutterRequiresARecentFrameAfterTheCueStarted() {
        val stability = GroupPhotoStability(expectedCount = 2)
        for (time in listOf(100L, 450L, 800L)) stability.observe(frame(time))
        assertTrue(stability.ready(810))
        assertFalse(stability.readyAfterCue(900, cueStartedMs = 810))

        stability.observe(frame(950, centered.reversed()))
        assertTrue(stability.readyAfterCue(1_000, cueStartedMs = 810))
        assertFalse(stability.readyAfterCue(1_851, cueStartedMs = 810))
    }

    @Test
    fun losingAVisibleFaceDuringTheCueInvalidatesThatCue() {
        val stability = GroupPhotoStability(expectedCount = 2)
        for (time in listOf(100L, 450L, 800L)) stability.observe(frame(time))
        stability.observe(frame(950, listOf(leftFace)))
        for (time in listOf(1_000L, 1_350L, 1_700L)) stability.observe(frame(time))

        assertTrue(stability.ready(1_710))
        assertFalse(stability.readyAfterCue(1_710, cueStartedMs = 810))
    }

    @Test
    fun movementAndAnAnalysisGapEachRestartTheStableWindow() {
        val stability = GroupPhotoStability(expectedCount = 2)
        for (time in listOf(100L, 450L, 800L)) stability.observe(frame(time))
        stability.observe(frame(900, listOf(leftFace.copy(top = 0.35f, bottom = 0.53f), rightFace)))
        assertFalse(stability.ready(910))

        stability.observe(frame(2_000))
        stability.observe(frame(2_400))
        assertFalse(stability.ready(2_410))
    }

    @Test
    fun faceAtTheEdgeDirectsTheCameraAndBlocksCapture() {
        val frame = frame(100, listOf(leftFace, rightFace.copy(left = 0.90f, right = 1.01f)))
        assertEquals(GroupPhotoAdjustment.RIGHT, groupPhotoAdjustment(frame, expectedCount = 2))
        assertFalse(groupPhotoIsFramed(frame, expectedCount = 2))
    }

    @Test
    fun missingBodyDetectionsAllowCaptureButAnExtraPersonBlocksIt() {
        assertTrue(groupPhotoIsFramed(frame(100), expectedCount = 2))
        val withExtra = frame(100).copy(
            people = listOf(
                GroupPhotoBox(0.15f, 0.15f, 0.38f, 0.90f),
                GroupPhotoBox(0.58f, 0.15f, 0.82f, 0.90f),
                GroupPhotoBox(0.40f, 0.16f, 0.54f, 0.90f),
            ),
        )
        assertTrue(groupPhotoHasExtraPerson(withExtra, expectedCount = 2))
        assertFalse(groupPhotoIsFramed(withExtra, expectedCount = 2))
    }

    @Test
    fun spokenCountsAcceptJapaneseNumeralsAndRejectOutOfRangeCommands() {
        assertEquals(6, groupPhotoSpokenCount("６人で撮って"))
        assertEquals(12, groupPhotoSpokenCount("十二人でお願いします"))
        assertEquals(20, groupPhotoSpokenCount("二十人"))
        assertNull(groupPhotoSpokenCount("21人で撮って"))
        assertNull(groupPhotoSpokenCount("百六人で撮って"))
        assertNull(groupPhotoSpokenCount("3.5人で撮って"))
        assertNull(groupPhotoSpokenCount("あと5秒で撮って"))
    }

    @Test
    fun automaticallyFormattedSpeechKeepsBareAndSpokenCountsUsable() {
        for (text in listOf("6。", "６。", "六。", "６人で撮って。"))
            assertEquals(text, 6, groupPhotoSpokenCount(text))
        assertNull(groupPhotoSpokenCount("3.5。"))
    }

    private fun frame(time: Long, faces: List<GroupPhotoBox> = centered) = GroupPhotoFrame(faces, emptyList(), time)
}
