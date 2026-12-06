package io.github.ninbyo02.lami.util

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalChatVideoPreparerTest {
    @Test
    fun samplesTheCentersOfFiveIntervalsInOrder() {
        assertEquals(listOf(400L, 1_200L, 2_000L, 2_800L, 3_600L), localVideoFrameTimestamps(4_000L, 5))
    }

    @Test
    fun aSingleFrameUsesTheCenterOfTheClip() {
        assertEquals(listOf(2_000L), localVideoFrameTimestamps(4_000L, 1))
    }

    @Test
    fun zeroDurationDoesNotRequestDuplicateTimestamps() {
        assertEquals(listOf(0L), localVideoFrameTimestamps(0L, 5))
    }
}
