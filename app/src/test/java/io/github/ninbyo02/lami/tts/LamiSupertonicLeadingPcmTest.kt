package io.github.ninbyo02.lami.tts

import org.junit.Assert.*
import org.junit.Test

class LamiSupertonicLeadingPcmTest {
    @Test fun longQuietPrefixAcrossChunksKeepsAGuardAndEverySpeechSample() {
        val quiet = FloatArray(24_000 / 2)
        val speech = FloatArray(4_800) { if (it % 2 == 0) 0.1f else -0.1f }
        val source = quiet + speech
        val original = source.copyOf()
        val trim = LamiSupertonicLeadingPcm()
        val actual = mutableListOf<FloatArray>()
        for (first in source.indices step 317) trim.append(source.copyOfRange(first, minOf(first + 317, source.size)))?.let(actual::add)
        trim.finish()?.let(actual::add)
        val expected = FloatArray(1_920) + speech
        assertArrayEquals(expected, actual.fold(FloatArray(0)) { a, b -> a + b }, 0f)
        assertArrayEquals(original, source, 0f)
        assertEquals(10_080, trim.trimmedFrames)
    }

    @Test fun shortInitialClosurePassesUnchanged() {
        val source = FloatArray(3_600) + FloatArray(1_000) { 0.04f }
        val trim = LamiSupertonicLeadingPcm()
        assertArrayEquals(source, trim.append(source), 0f)
        assertEquals(0, trim.trimmedFrames)
    }

    @Test fun immediateWeakOnsetAndFollowingQuietAreRetained() {
        val onset = FloatArray(240) { 0.0033f }
        val next = FloatArray(14_000)
        val trim = LamiSupertonicLeadingPcm()
        assertArrayEquals(onset, trim.append(onset), 0f)
        assertSame(next, trim.append(next))
        assertEquals(0, trim.trimmedFrames)
    }

    @Test fun uncertaintyHasABoundedWaitAndPreservesASilentStream() {
        val trim = LamiSupertonicLeadingPcm()
        assertNull(trim.append(FloatArray(12_000)))
        assertArrayEquals(FloatArray(24_000), trim.append(FloatArray(12_000)), 0f)
        assertNull(trim.finish())
        assertEquals(0, trim.trimmedFrames)
    }

    @Test fun incompleteFinalWindowIsNeverDiscarded() {
        val trim = LamiSupertonicLeadingPcm()
        val input = FloatArray(123) { 0.002f }
        assertNull(trim.append(input))
        assertArrayEquals(input, trim.finish(), 0f)
        assertNull(trim.finish())
    }
}
