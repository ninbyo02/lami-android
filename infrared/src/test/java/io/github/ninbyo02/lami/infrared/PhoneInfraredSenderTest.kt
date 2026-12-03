package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneInfraredSenderTest {
    private val supported = PhoneIrCapabilities(true, listOf(30_000..80_000))

    @Test
    fun convertsExactCarrierAndRetainsAlternatingMeasuredIntervals() {
        val signal = RemoSignal("us", 39, listOf(2_401, 601, 1_201, 27_000))

        val transmission = preparePhoneIrTransmission(signal, supported)

        assertEquals(39_000, transmission.carrierFrequencyHz)
        assertEquals(signal.data, transmission.patternMicroseconds)
        assertEquals(31_203L, transmission.durationMicroseconds)
    }

    @Test
    fun snapshotsPatternWithoutChangingOrRetainingMutableOriginal() {
        val source = mutableListOf(2_400, 600, 1_200)
        val signal = RemoSignal("us", 40, source)
        val transmission = preparePhoneIrTransmission(signal, supported)
        assertEquals(listOf(2_400, 600, 1_200), source)

        source[0] = 10
        source.add(500)

        assertEquals(listOf(2_400, 600, 1_200), transmission.patternMicroseconds)
        assertEquals(4_200L, transmission.durationMicroseconds)
        assertThrows(UnsupportedOperationException::class.java) {
            (transmission.patternMicroseconds as MutableList<Int>)[0] = 50
        }
    }

    @Test
    fun supportsBothCarrierRangeBoundariesAndDisjointRanges() {
        val capabilities = PhoneIrCapabilities(true, listOf(30_000..39_000, 50_000..80_000))
        listOf(30, 39, 50, 80).forEach { frequency ->
            assertEquals(frequency * 1_000,
                preparePhoneIrTransmission(RemoSignal("us", frequency, listOf(1)), capabilities).carrierFrequencyHz)
        }
        assertTrue(failure(RemoSignal("us", 40, listOf(1)), capabilities).contains("40 kHz"))
    }

    @Test
    fun rejectsAbsentEmitterAndKeepsSpecificCapabilityProblem() {
        val noEmitter = PhoneIrCapabilities(false, emptyList())
        assertTrue(failure(capabilities = noEmitter).contains("赤外線送信機能がありません"))
        val serviceProblem = PhoneIrCapabilities(false, emptyList(), "赤外線サービスに接続できません。")
        assertEquals(serviceProblem.problem, failure(capabilities = serviceProblem))
    }

    @Test
    fun rejectsUnknownOrMalformedCarrierRanges() {
        assertTrue(failure(capabilities = PhoneIrCapabilities(true, emptyList())).contains("周波数を取得できません"))
        listOf(0..80_000, 40_000..30_000).forEach { malformed ->
            assertTrue(failure(capabilities = PhoneIrCapabilities(true, listOf(malformed)))
                .contains("周波数を取得できません"))
        }
        val problem = PhoneIrCapabilities(true, listOf(30_000..80_000), "赤外線サービスが応答しません。")
        assertEquals(problem.problem, failure(capabilities = problem))
    }

    @Test
    fun mergesSamePhaseIntervalsAroundInternalZeroWithoutChangingTheWaveform() {
        val data = listOf(2_400, 0, 600, 25_000)
        val signal = RemoSignal("us", 39, data)

        val transmission = preparePhoneIrTransmission(signal, supported)

        assertEquals(listOf(3_000, 25_000), transmission.patternMicroseconds)
        assertEquals(28_000L, transmission.durationMicroseconds)
        assertSameTimeline(data, transmission.patternMicroseconds)
        assertEquals(data, signal.data)
    }

    @Test
    fun mergesOffRunsAndHandlesConsecutiveInternalZerosWithTheirOriginalPhases() {
        listOf(
            listOf(100, 200, 0, 300, 400) to listOf(100, 500, 400),
            listOf(100, 0, 0, 200, 300) to listOf(100, 200, 300),
            listOf(100, 0, 0, 0, 200) to listOf(300),
            listOf(100, 0, 200, 0, 300, 400, 0, 500, 600) to listOf(600, 900, 600),
        ).forEach { (captured, expected) ->
            val transmission = preparePhoneIrTransmission(RemoSignal("us", 39, captured), supported)
            assertEquals(expected, transmission.patternMicroseconds)
            assertSameTimeline(captured, transmission.patternMicroseconds)
        }
    }

    @Test
    fun rejectsZeroAtEitherBoundaryAndNegativeIntervals() {
        listOf(
            listOf(0), listOf(0, 100, 200), listOf(100, 200, 0),
        ).forEach { captured ->
            assertTrue(failure(RemoSignal("us", 39, captured)).contains("負の時間区間"))
        }
        // The model rejects negatives on construction; keep the sender defensive against a
        // caller changing a mutable list after that initial validation.
        (0..2).forEach { index ->
            val captured = mutableListOf(100, 200, 300)
            val signal = RemoSignal("us", 39, captured)
            captured[index] = -1
            assertTrue(failure(signal).contains("負の時間区間"))
        }
    }

    @Test
    fun refusesOverflowWhileMergingAndRetainsTwoSecondLimitAfterZeroNormalization() {
        assertTrue(failure(RemoSignal("us", 39, listOf(Int.MAX_VALUE, 0, 1)))
            .contains("2 秒未満"))
        assertEquals(listOf(1_999_999), preparePhoneIrTransmission(
            RemoSignal("us", 39, listOf(1_000_000, 0, 999_999)), supported).patternMicroseconds)
        assertTrue(failure(RemoSignal("us", 39, listOf(1_000_000, 0, 1_000_000)))
            .contains("2 秒未満"))
    }

    @Test
    fun retainsPositiveOverflowSizedMarksAndEveryTransitionAroundThem() {
        val captured = listOf(3_400, 1_798, 360, 61, 65_535, 468, 376)
        val transmission = preparePhoneIrTransmission(RemoSignal("us", 36, captured), supported)
        assertEquals(captured, transmission.patternMicroseconds)
        assertSameTimeline(captured, transmission.patternMicroseconds)
    }

    @Test
    fun acceptsOnlySignalsShorterThanTwoSeconds() {
        val almostTwoSeconds = RemoSignal("us", 39, listOf(1_000_000, 999_999))
        assertEquals(1_999_999L, preparePhoneIrTransmission(almostTwoSeconds, supported).durationMicroseconds)
        assertTrue(failure(RemoSignal("us", 39, listOf(1_000_000, 1_000_000))).contains("2 秒未満"))
        assertTrue(failure(RemoSignal("us", 39, listOf(1_000_000, 1_000_001))).contains("2 秒未満"))
    }

    @Test
    fun sumsLongSignalsWithoutIntegerOverflow() {
        assertTrue(failure(RemoSignal("us", 39, listOf(Int.MAX_VALUE, Int.MAX_VALUE, 100)))
            .contains("2 秒未満"))
    }

    @Test
    fun retainsOddLengthPatternsWithoutAddingAnExtraPulse() {
        val signal = RemoSignal("us", 38, listOf(9_000, 4_500, 560))
        assertEquals(signal.data, preparePhoneIrTransmission(signal, supported).patternMicroseconds)
    }

    private fun failure(
        signal: RemoSignal = RemoSignal("us", 39, listOf(2_400, 600, 1_200)),
        capabilities: PhoneIrCapabilities = supported,
    ): String = assertThrows(PhoneIrException::class.java) {
        preparePhoneIrTransmission(signal, capabilities)
    }.message.orEmpty()

    /** Compare physical state at every time boundary, independently of the merging algorithm. */
    private fun assertSameTimeline(original: List<Int>, playback: List<Int>) {
        fun boundaries(pattern: List<Int>): List<Long> = pattern.runningFold(0L) { time, duration -> time + duration }
        fun stateAt(pattern: List<Int>, time: Long): Boolean {
            var end = 0L
            pattern.forEachIndexed { index, duration ->
                end += duration
                if (time < end) return index % 2 == 0
            }
            error("Time must be inside the waveform")
        }
        val originalBoundaries = boundaries(original)
        val playbackBoundaries = boundaries(playback)
        assertEquals(originalBoundaries.last(), playbackBoundaries.last())
        val total = originalBoundaries.last()
        (originalBoundaries + playbackBoundaries).filter { it < total }.distinct().forEach { time ->
            assertEquals("IR state at $time us", stateAt(original, time), stateAt(playback, time))
        }
    }
}
