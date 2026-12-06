package io.github.ninbyo02.remotest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoSignalPlaybackTest {
    @Test
    fun realSixFrameCaptureBecomesThreeCleanPeriodsWithoutChangingSavedSignal() {
        val original = javaClass.getResourceAsStream("/remo/sony-volume-up-capture.json")!!
            .bufferedReader().use { RemoSignal.parse(it.readText()) }
        val originalJson = original.toJson()
        val plan = RemoSignalPlayback.analyze(original)

        assertEquals(RemoPlaybackProtocol.SONY_SIRC, plan.protocol)
        assertEquals(12, plan.bitCount)
        assertEquals(6, plan.capturedFrameCount)
        assertEquals(5, plan.validFrameCount)
        assertEquals(3, plan.playbackFrameCount)
        assertTrue(plan.shortened)
        assertEquals(39, plan.signal.freq)
        assertEquals(78, plan.signal.data.size)
        assertEquals(135_000L, plan.signal.data.sumOf { it.toLong() })
        assertFalse(plan.signal.data.contains(65_535))
        assertEquals(originalJson, original.toJson())
        assertSame(original, plan.original)
        // Keep the first three undamaged measured frames, with OFF gaps in the correct positions.
        repeat(3) { frame ->
            assertEquals(original.data.subList(frame * 26, frame * 26 + 25), plan.signal.data.subList(frame * 26, frame * 26 + 25))
            assertEquals(45_000, plan.signal.data.subList(frame * 26, (frame + 1) * 26).sum())
        }
    }

    @Test
    fun recognizesSony12And15And20AtMeasuredCarrierWithoutReencodingBits() {
        listOf(12, 15, 20).forEach { bitCount ->
            val frame = sonyFrame(bitCount, 0x592)
            val original = capture(List(6) { frame }, frequency = 36)
            val plan = RemoSignalPlayback.analyze(original)
            assertEquals(bitCount, plan.bitCount)
            assertEquals(3, plan.playbackFrameCount)
            assertEquals(36, plan.signal.freq)
            assertEquals(135_000, plan.signal.data.sum())
            repeat(3) { index ->
                assertEquals(frame, plan.signal.data.subList(index * (frame.size + 1), index * (frame.size + 1) + frame.size))
            }
        }
    }

    @Test
    fun leavesUnknownWaveformAndCarrierUnchanged() {
        val unknown = RemoSignal("us", 38, listOf(9000, 4500, 560, 560, 560, 1690, 560))
        assertSame(unknown, RemoSignalPlayback.singlePress(unknown))
        listOf(35, 45).forEach { frequency ->
            val original = capture(List(6) { sonyFrame(12, 0x92) }, frequency)
            assertSame(original, RemoSignalPlayback.singlePress(original))
        }
    }

    @Test
    fun preservesOneToThreeFramesAndDoesNotInventMissingRepetitions() {
        (1..3).forEach { count ->
            val original = capture(List(count) { sonyFrame(12, 0x92) })
            assertSame(original, RemoSignalPlayback.singlePress(original))
        }
    }

    @Test
    fun preservesMacroWhenLaterFrameContainsAnotherCommandOrBitCount() {
        val frame = sonyFrame(12, 0x92)
        listOf(sonyFrame(12, 0x93), sonyFrame(15, 0x92)).forEach { different ->
            val original = capture(List(5) { frame } + listOf(different))
            assertSame(original, RemoSignalPlayback.singlePress(original))
        }
    }

    @Test
    fun damagedFramesMustStillMatchAndAreNeverUsedForPlayback() {
        val frame = sonyFrame(12, 0x92)
        val damaged = insertOverflow(frame)
        val original = capture(listOf(damaged, frame, damaged, frame, frame, frame))
        val plan = RemoSignalPlayback.analyze(original)
        assertTrue(plan.shortened)
        assertEquals(6, plan.capturedFrameCount)
        assertEquals(4, plan.validFrameCount)
        assertFalse(plan.signal.data.contains(65_535))

        val differentDamaged = insertOverflow(sonyFrame(12, 0x93))
        val mixed = capture(listOf(frame, frame, frame, differentDamaged, frame))
        assertSame(mixed, RemoSignalPlayback.singlePress(mixed))
    }

    @Test
    fun needsThreeUndamagedFramesAndRejectsUnexplainedDamageOrBadCadence() {
        val frame = sonyFrame(12, 0x92)
        val damaged = insertOverflow(frame)
        val insufficient = capture(listOf(frame, damaged, frame, damaged))
        assertSame(insufficient, RemoSignalPlayback.singlePress(insufficient))

        val unexplained = frame.toMutableList().apply { this[3] = 100 }
        val badFrame = capture(listOf(frame, frame, frame, unexplained, frame))
        assertSame(badFrame, RemoSignalPlayback.singlePress(badFrame))

        val badCadence = capture(List(6) { frame }).let { signal ->
            signal.copy(data = signal.data.toMutableList().apply { this[25] += 10_000 })
        }
        assertSame(badCadence, RemoSignalPlayback.singlePress(badCadence))

        val invalidTail = capture(List(6) { frame }).let { it.copy(data = it.data + listOf(600, 700)) }
        assertSame(invalidTail, RemoSignalPlayback.singlePress(invalidTail))
    }

    @Test
    fun preservesSignalWhenUnselectedFinalFrameCannotFitSonyRepeatPeriod() {
        val allOnes = (1 shl 20) - 1
        val normalFrame = sonyFrame(20, allOnes)
        // Every individual interval fits the decoder's tolerance, and the bits match, but this
        // unselected final frame lasts 48.8 ms before any OFF gap. It cannot form a 45 ms period.
        val oversizedFinalFrame = normalFrame.mapIndexed { index, _ ->
            when {
                index == 0 -> 2800
                index % 2 == 1 -> 850
                else -> 1450
            }
        }
        assertEquals(48_800, oversizedFinalFrame.sum())
        val original = capture(List(5) { normalFrame } + listOf(oversizedFinalFrame))
        assertSame(original, RemoSignalPlayback.singlePress(original))
        assertFalse(RemoSignalPlayback.analyze(original).shortened)
    }

    private fun sonyFrame(bitCount: Int, bits: Int): List<Int> = buildList {
        add(2400)
        add(600)
        repeat(bitCount) { bit ->
            add(if ((bits and (1 shl bit)) == 0) 600 else 1200)
            if (bit < bitCount - 1) add(600)
        }
    }

    private fun insertOverflow(frame: List<Int>): List<Int> = frame.toMutableList().apply {
        val off = this[1]
        this[1] = 72
        add(2, 65_535)
        add(3, off - 72)
    }

    private fun capture(frames: List<List<Int>>, frequency: Int = 39): RemoSignal {
        val data = buildList {
            frames.forEachIndexed { index, frame ->
                addAll(frame)
                if (index < frames.lastIndex) {
                    val durationWithoutOverflow = frame.filter { it != 65_535 }.sum()
                    add(45_000 - durationWithoutOverflow)
                }
            }
        }
        return RemoSignal("us", frequency, data)
    }
}
