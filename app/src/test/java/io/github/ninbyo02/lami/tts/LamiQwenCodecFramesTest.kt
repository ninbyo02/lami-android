package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LamiQwenCodecFramesTest {
    @Test
    fun singleLaneChecksEosBeforeAtAndBeyondTalkerCapacity() = runBlocking {
        assertSingleLaneBoundary(capacity = 8, prefillSize = 4, maxAudioFrames = 8, frameLimit = 4)
    }

    @Test
    fun singleLaneChecksEosBeforeAtAndBeyondRealtimeFrameLimit() = runBlocking {
        assertSingleLaneBoundary(capacity = 256, prefillSize = 16, maxAudioFrames = 128, frameLimit = 128)
    }

    @Test
    fun pairedLanesFinishIndependentlyBeforeAndAtTheirLimits() = runBlocking {
        for (exactLane in 0..1) {
            val early = TestLane(capacity = 10, prefillSize = 6, eosAfter = 3)
            val exact = TestLane(capacity = 10, prefillSize = 4, eosAfter = 6)
            val lanes = if (exactLane == 0) listOf(exact, early) else listOf(early, exact)
            val result = runCodec(lanes)

            assertFalse(result.hitLimit)
            assertEquals(listOf(1 - exactLane, exactLane), result.completedLanes)
            assertEquals(List(3) { listOf(0, 1) } + List(3) { listOf(exactLane) }, result.batches)
            early.assertPositions(3)
            exact.assertPositions(6)
        }
    }

    @Test
    fun pairedLaneRejectsExtraAudioAfterTheOtherLaneFinishes() = runBlocking {
        val early = TestLane(capacity = 10, prefillSize = 6, eosAfter = 3)
        val overflow = TestLane(capacity = 10, prefillSize = 4, eosAfter = 7)
        val result = runCodec(listOf(early, overflow))

        assertTrue(result.hitLimit)
        assertEquals(listOf(0), result.completedLanes)
        assertEquals(List(3) { listOf(0, 1) } + List(3) { listOf(1) }, result.batches)
        early.assertPositions(3)
        overflow.assertPositions(6)
    }

    private suspend fun assertSingleLaneBoundary(
        capacity: Int, prefillSize: Int, maxAudioFrames: Int, frameLimit: Int,
    ) {
        for (eosAfter in frameLimit - 1..frameLimit + 1) {
            val lane = TestLane(capacity, prefillSize, eosAfter, maxAudioFrames)
            val result = runCodec(listOf(lane))
            val hitLimit = eosAfter > frameLimit
            val expectedFrames = minOf(eosAfter, frameLimit)

            assertEquals("EOS after $eosAfter frames", hitLimit, result.hitLimit)
            assertEquals(if (hitLimit) emptyList<Int>() else listOf(0), result.completedLanes)
            assertEquals(List(expectedFrames) { listOf(0) }, result.batches)
            lane.assertPositions(expectedFrames)
        }
    }

    private suspend fun runCodec(lanes: List<TestLane>): GenerationResult {
        val completed = mutableListOf<Int>()
        val batches = mutableListOf<List<Int>>()
        val hitLimit = try {
            generateQwenCodecFrames(
                budgets = lanes.map { it.budget },
                checkActive = {},
                sampleToken = { lane, frame -> lanes[lane].sampleToken(frame) },
                onEos = { completed += it },
                onFrameLimit = { throw TestFrameLimit() },
            ) { pending ->
                batches += pending.map { it.lane }
                pending.forEach { lanes[it.lane].append(it) }
            }
            false
        } catch (_: TestFrameLimit) {
            true
        }
        return GenerationResult(hitLimit, completed, batches)
    }

    private class TestFrameLimit : IllegalStateException()

    private data class GenerationResult(
        val hitLimit: Boolean,
        val completedLanes: List<Int>,
        val batches: List<List<Int>>,
    )

    private class TestLane(
        private val capacity: Int,
        private val prefillSize: Int,
        private val eosAfter: Int,
        maxAudioFrames: Int = capacity,
    ) {
        val budget = QwenCodecFrameBudget(prefillSize, capacity, maxAudioFrames)
        private var hiddenPosition = prefillSize - 1
        private val sampledPositions = mutableListOf<Int>()
        private val audioPositions = mutableListOf<Int>()

        fun sampleToken(frame: Int): Int {
            assertEquals(prefillSize + frame - 1, hiddenPosition)
            sampledPositions += hiddenPosition
            return if (frame == eosAfter) QWEN_CODEC_EOS else 42
        }

        fun append(frame: QwenCodecFrame) {
            assertEquals(42, frame.token)
            assertEquals(hiddenPosition + 1, frame.position)
            assertTrue(frame.position in prefillSize until capacity)
            hiddenPosition = frame.position
            audioPositions += hiddenPosition
        }

        fun assertPositions(frames: Int) {
            assertEquals((prefillSize until prefillSize + frames).toList(), audioPositions)
            assertEquals((prefillSize - 1 until prefillSize + frames).toList(), sampledPositions)
        }
    }
}
