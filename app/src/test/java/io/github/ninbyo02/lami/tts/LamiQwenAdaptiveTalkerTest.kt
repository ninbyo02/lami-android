package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LamiQwenAdaptiveTalkerTest {
    private class Fake : LamiQwenAdaptiveTalker.NativeApi {
        val opened = mutableListOf<Long>()
        val closed = mutableListOf<Long>()
        val grows = mutableListOf<Pair<Long, Long>>()
        val steps = mutableListOf<Pair<Long, Int>>()
        var restores = 0
        var saves = 0
        var failOpen: Long? = null
        var wrongCapacity: Long? = null
        var failClose: Long? = null
        override fun open(path: ByteArray, threads: Int, cacheMode: Int): Long {
            assertEquals(2, threads); assertEquals(1, cacheMode)
            val handle = path.decodeToString().toLong()
            if (handle == failOpen) error("open failure")
            opened += handle
            return handle
        }
        override fun capacity(handle: Long) = if (handle == wrongCapacity) 999 else handle.toInt()
        override fun reset(handle: Long) { assertEquals(64L, handle) }
        override fun step(handle: Long, input: FloatArray, cos: FloatArray, sin: FloatArray, position: Int): FloatArray {
            steps += handle to position
            return FloatArray(1024) { position.toFloat() }
        }
        override fun savePrefix(handle: Long, length: Int) {
            assertEquals(64L, handle); assertEquals(9, length); saves++
        }
        override fun restorePrefix(handle: Long) { assertEquals(64L, handle); restores++ }
        override fun growFrom(destination: Long, source: Long) { grows += destination to source }
        override fun close(handle: Long) { closed += handle; if (handle == failClose) error("close failure") }
    }
    private fun prefix() = List(12) { row -> FloatArray(1024) { row.toFloat() } }

    @Test fun growsOnlyAtCapacityAndResetStartsSmall() = runBlocking {
        val native = Fake()
        val stage = LamiQwenAdaptiveTalker.forTesting(native)
        stage.reset()
        for (position in 0 until 144) stage.step(FloatArray(1024), position) {}
        assertEquals(listOf(128L to 64L, 256L to 128L), native.grows)
        assertEquals(64L to 63, native.steps[63])
        assertEquals(128L to 64, native.steps[64])
        assertEquals(256L to 128, native.steps[128])
        stage.reset()
        stage.step(FloatArray(1024), 0) {}
        assertEquals(64L to 0, native.steps.last())
        stage.close(); stage.close()
        assertEquals(listOf(256L, 128L, 64L), native.closed)
    }

    @Test fun exactPrefixSkipsNineStepsAndProtectsCachedHiddenOwnership() = runBlocking {
        val native = Fake(); val stage = LamiQwenAdaptiveTalker.forTesting(native); val input = prefix()
        stage.reset(); assertNull(stage.preparePrefill(input))
        for (position in 0 until 9) stage.step(input[position], position) {}.fill(-999f)
        stage.reset()
        val reuse = checkNotNull(stage.preparePrefill(input))
        assertEquals(9, reuse.frames); assertEquals(8f, reuse.hidden[0], 0f)
        reuse.hidden.fill(777f)
        stage.step(input[9], 9) {}
        stage.reset()
        assertEquals(8f, checkNotNull(stage.preparePrefill(input)).hidden[0], 0f)
        assertEquals(2, native.restores); assertEquals(2, stage.prefixHits)
        assertEquals(1, native.saves)
        stage.close()
    }

    @Test fun changedPrefixFloatBitsMissIncludingSignedZero() = runBlocking {
        val native = Fake(); val stage = LamiQwenAdaptiveTalker.forTesting(native); val input = prefix()
        stage.reset(); stage.preparePrefill(input)
        for (position in 0 until 9) stage.step(input[position], position) {}
        input[0][0] = -0.0f
        stage.reset()
        assertNull(stage.preparePrefill(input)); assertEquals(0, native.restores)
        for (position in 0 until 9) stage.step(input[position], position) {}
        stage.reset(); assertNotNull(stage.preparePrefill(input)); assertEquals(1, native.restores)
        stage.close()
    }

    @Test fun partialInitializationClosesEveryOpenedHandle() {
        for (wrong in listOf(false, true)) {
            val native = Fake()
            if (wrong) native.wrongCapacity = 128L else native.failOpen = 128L
            assertThrows(IllegalStateException::class.java.takeUnless { wrong } ?: IllegalArgumentException::class.java) {
                LamiQwenAdaptiveTalker.forTesting(native)
            }
            assertEquals(if (wrong) listOf(128L, 64L) else listOf(64L), native.closed)
        }
    }

    @Test fun closeFailureDoesNotLeakOtherHandles() {
        val native = Fake().apply { failClose = 256L }
        val stage = LamiQwenAdaptiveTalker.forTesting(native)
        assertThrows(IllegalStateException::class.java) { stage.close() }
        assertEquals(listOf(256L, 128L, 64L), native.closed)
        stage.close()
        assertEquals(3, native.closed.size)
        assertThrows(IllegalStateException::class.java) { stage.reset() }
    }

    @Test fun cancellationAfterNativeStepCanBeResetWithoutReusingFailedPosition() = runBlocking {
        val native = Fake(); val stage = LamiQwenAdaptiveTalker.forTesting(native)
        stage.reset()
        var checks = 0
        try {
            stage.step(FloatArray(1024), 0) {
                checks++
                if (checks == 2) throw CancellationException("after native")
            }
            fail("Cancellation expected")
        } catch (_: CancellationException) {}
        assertEquals(listOf(64L to 0), native.steps)
        stage.reset(); stage.step(FloatArray(1024), 0) {}
        assertEquals(2, native.steps.size)
        stage.close()
    }

    @Test fun rejectsInvalidSequenceAndInputsBeforeNativeCall() = runBlocking {
        val native = Fake(); val stage = LamiQwenAdaptiveTalker.forTesting(native)
        stage.reset()
        try { stage.step(FloatArray(1024), 1) {}; fail("sequence") } catch (_: IllegalArgumentException) {}
        try { stage.step(FloatArray(1024) { Float.NaN }, 0) {}; fail("finite") } catch (_: IllegalArgumentException) {}
        assertTrue(native.steps.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { stage.preparePrefill(listOf(FloatArray(3))) }
        stage.close()
    }
}
