package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.*
import org.junit.Test

class ToshibaAcProtocolTest {
    /** Independently decoded from labeled captures, not calculated using the encoder under test. */
    @Test
    fun labeledPublicCaptureBytesMatchCoolingHeatingDryAutoFanAndSingleOff() {
        val cases = listOf(
            state(ToshibaAcMode.COOL, 25) to "C2 3D BF 40 C0 3F C2 3D BF 40 C0 3F D5 66 00 00 00 3B",
            state(ToshibaAcMode.HEAT, 25) to "C2 3D BF 40 CC 33 C2 3D BF 40 CC 33 D5 66 00 00 00 3B",
            state(ToshibaAcMode.DRY, 25) to "C2 3D 1F E0 C4 3B C2 3D 1F E0 C4 3B D5 65 00 00 00 3A",
            state(ToshibaAcMode.AUTO, 25) to "C2 3D 1F E0 C8 37 C2 3D 1F E0 C8 37 D5 65 00 00 00 3A",
            state(ToshibaAcMode.FAN, 26) to "C2 3D BF 40 E4 1B C2 3D BF 40 E4 1B D5 66 00 00 00 3B",
            ToshibaAcState() to "C2 3D 7B 84 E0 1F C2 3D 7B 84 E0 1F",
        )
        cases.forEach { (settings, expected) -> assertEquals(hex(expected), toshibaAcBytes(settings)) }
    }

    @Test
    fun recordedTwentyFourDegreeFanVariantsKeepThePayloadAndExtensionConsistent() {
        val cases = listOf(
            ToshibaAcFan.QUIET to "C2 3D FF 00 40 BF C2 3D FF 00 40 BF D5 01 00 00 00 D6",
            ToshibaAcFan.LOW to "C2 3D 9F 60 40 BF C2 3D 9F 60 40 BF D5 28 00 00 00 FD",
            ToshibaAcFan.MEDIUM to "C2 3D 5F A0 40 BF C2 3D 5F A0 40 BF D5 3C 00 00 00 11",
            ToshibaAcFan.HIGH to "C2 3D 3F C0 40 BF C2 3D 3F C0 40 BF D5 50 00 00 00 25",
            ToshibaAcFan.POWERFUL to "C2 3D 3F C0 40 BF C2 3D 3F C0 40 BF D5 64 00 02 00 3B",
        )
        cases.forEach { (fan, expected) -> assertEquals(hex(expected), toshibaAcBytes(state(ToshibaAcMode.COOL, 24, fan))) }
    }

    @Test
    fun temperatureCodesFollowAllRecordedHeatTemperaturesRatherThanBinaryOrAnAlias() {
        val expectedModeBytes = listOf(0x0C, 0x1C, 0x3C, 0x2C, 0x6C, 0x7C, 0x5C,
            0x4C, 0xCC, 0xDC, 0x9C, 0x8C, 0xAC, 0xBC)
        (17..30).forEachIndexed { index, temp ->
            val bytes = toshibaAcBytes(state(ToshibaAcMode.HEAT, temp))
            assertEquals(expectedModeBytes[index], bytes[4])
            assertEquals(expectedModeBytes[index] xor 0xFF, bytes[5])
            assertEquals(0, bytes[15])
        }
        assertEquals(14, expectedModeBytes.distinct().size)
    }

    @Test
    fun normalizationRejectsUnsupportedTemperaturesAndCanonicalizesIgnoredWireFields() {
        listOf(Int.MIN_VALUE, 0, 15, 31, Int.MAX_VALUE).forEach { temp ->
            assertThrows(IllegalArgumentException::class.java) { toshibaAcSignal(state(ToshibaAcMode.COOL, temp)) }
            assertThrows(IllegalArgumentException::class.java) { normalizeToshibaAcState(ToshibaAcState(temperatureC = temp)) }
        }
        listOf(ToshibaAcMode.DRY, ToshibaAcMode.AUTO).forEach { mode ->
            assertEquals(state(mode, 25), normalizeToshibaAcState(state(mode, 25, ToshibaAcFan.POWERFUL)))
            assertEquals(toshibaAcBytes(state(mode, 25)), toshibaAcBytes(state(mode, 25, ToshibaAcFan.QUIET)))
        }
        assertEquals(state(ToshibaAcMode.FAN, 26, ToshibaAcFan.LOW), normalizeToshibaAcState(state(ToshibaAcMode.FAN, 17, ToshibaAcFan.LOW)))
        val desiredOff = ToshibaAcState(false, ToshibaAcMode.HEAT, 30, ToshibaAcFan.HIGH)
        assertEquals(desiredOff, normalizeToshibaAcState(desiredOff))
        assertEquals(toshibaAcBytes(ToshibaAcState()), toshibaAcBytes(desiredOff))
        assertEquals(ToshibaAcState(), identifyToshibaAcState(toshibaAcSignal(desiredOff)))
    }

    @Test
    fun everySupportedWireStateRoundTripsWithoutChangingTheInput() {
        ToshibaAcMode.values().forEach { mode ->
            ToshibaAcFan.values().forEach { fan ->
                (34..60).forEach { halfDegrees ->
                    val settings = ToshibaAcState(true, mode, halfDegrees / 2.0, fan)
                    assertEquals(normalizeToshibaAcState(settings), identifyToshibaAcState(toshibaAcSignal(settings)))
                }
            }
        }
        assertEquals(ToshibaAcState(), identifyToshibaAcState(toshibaAcSignal(ToshibaAcState())))
    }

    @Test
    fun frameBoundariesBitOrderAndLengthsRepresentOneExplicitPressUnderTwoSeconds() {
        val on = toshibaAcSignal(state(ToshibaAcMode.COOL, 25))
        assertEquals(38, on.freq)
        assertEquals("us", on.format)
        assertEquals(300, on.data.size)
        assertEquals(listOf(4598, 4631, 592, 1708, 592, 1708, 592, 592), on.data.take(8))
        assertEquals(listOf(592, 5485, 4598, 4631), on.data.subList(98, 102))
        assertEquals(listOf(592, 5485, 4598, 4631), on.data.subList(198, 202))
        assertEquals(listOf(592, 109455), on.data.takeLast(2))
        val off = toshibaAcSignal(ToshibaAcState())
        assertEquals(200, off.data.size)
        assertEquals(listOf(592, 109455), off.data.takeLast(2))
        listOf(on, off).forEach { signal ->
            assertTrue(signal.data.all { it > 0 })
            assertTrue(signal.data.sumOf { it.toLong() } < 2_000_000)
        }
    }

    @Test
    fun strictRecognitionRejectsAlteredRepeatsExtensionsGapsAndCapturedTimingApproximations() {
        val original = toshibaAcSignal(state(ToshibaAcMode.COOL, 25))
        assertNull(identifyToshibaAcState(original.copy(freq = 39)))
        // Signal validation rejects an unsupported unit before protocol recognition.
        assertThrows(IllegalArgumentException::class.java) { original.copy(format = "raw") }
        assertNull(identifyToshibaAcState(original.copy(data = original.data.dropLast(1))))
        assertNull(identifyToshibaAcState(original.copy(data = original.data + original.data)))
        listOf(0, 2, 99, 102, 199, 202, 203, 297, 299).forEach { index ->
            val modified = original.data.toMutableList().also { it[index]++ }
            assertNull("Accepted modified interval $index", identifyToshibaAcState(original.copy(data = modified)))
        }
        // A fully valid timing sequence with a wrong repeated payload is also rejected.
        val corruptRepeat = original.data.toMutableList().also { it[103] = 592 }
        assertNull(identifyToshibaAcState(original.copy(data = corruptRepeat)))
        val shortOff = toshibaAcSignal(ToshibaAcState()).data.take(100)
        assertNull(identifyToshibaAcState(RemoSignal("us", 38, shortOff)))
    }

    @Test
    fun userCollectedCoolingTemperaturesHaveIndependentIntegerAndHalfDegreeVectors() {
        // Both captures per setting independently decode to these bytes in
        // artifacts/ac-collected-data-review-20261108/decoded-root.json. Actual captured
        // timings differ from the nominal generated timings; this verifies the logical bytes.
        val cases = listOf(
            26.0 to "C2 3D BF 40 D0 2F C2 3D BF 40 D0 2F D5 66 00 00 00 3B",
            26.5 to "C2 3D BF 40 D0 2F C2 3D BF 40 D0 2F D5 66 20 00 00 5B",
            27.0 to "C2 3D BF 40 90 6F C2 3D BF 40 90 6F D5 66 00 00 00 3B",
        )
        cases.forEach { (temperature, bytes) ->
            val settings = ToshibaAcState(power = true, temperatureC = temperature)
            assertEquals(hex(bytes), toshibaAcBytes(settings))
            assertEquals(settings, identifyToshibaAcState(toshibaAcSignal(settings)))
            assertEquals((temperature * 2).toInt(), settings.temperatureHalfDegrees)
        }
    }

    @Test
    fun halfDegreeDomainRejectsNonFiniteFractionsAndOutOfBoundsWithoutRounding() {
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.0,
            15.0, 16.5, 16.999999999999996, 17.25, 26.1, 26.499999999999996, 29.75, 30.000000000000004, 30.5).forEach { invalid ->
            assertThrows("Accepted $invalid", IllegalArgumentException::class.java) {
                ToshibaAcState(temperatureC = invalid)
            }
            assertThrows("Accepted OFF $invalid", IllegalArgumentException::class.java) {
                normalizeToshibaAcState(ToshibaAcState(power = false, temperatureC = invalid))
            }
        }
        val cloudMinimum = ToshibaAcState(power = true, temperatureC = 16.0)
        assertEquals(32, cloudMinimum.temperatureHalfDegrees)
        assertThrows(IllegalArgumentException::class.java) { toshibaAcBytes(cloudMinimum) }
        assertEquals(34, ToshibaAcState(temperatureC = 17.0).temperatureHalfDegrees)
        assertEquals(59, ToshibaAcState(temperatureC = 29.5).temperatureHalfDegrees)
        assertEquals(60, ToshibaAcState(temperatureC = 30.0).temperatureHalfDegrees)
        assertEquals(ToshibaAcState(temperatureC = 26.0), ToshibaAcState(temperatureC = 26))
        assertEquals(ToshibaAcState(true, ToshibaAcMode.HEAT, 22.0, ToshibaAcFan.LOW),
            ToshibaAcState(true, ToshibaAcMode.HEAT, 22, ToshibaAcFan.LOW))
    }

    @Test
    fun halfDegreeCompatibilityExtensionPreservesIntegerPayloadAndOtherFlagsAcrossModes() {
        // Generalizing the measured cooling/auto 26.5 flag is compatibility behavior. These
        // checks establish encoding consistency, not physical operation of other settings.
        ToshibaAcMode.values().forEach { mode ->
            ToshibaAcFan.values().forEach { fan ->
                (34..59).filter { it % 2 == 1 }.forEach { halfDegrees ->
                    val temperature = halfDegrees / 2.0
                    val halfState = ToshibaAcState(true, mode, temperature, fan)
                    val integerState = ToshibaAcState(true, mode, (halfDegrees / 2).toDouble(), fan)
                    val half = toshibaAcBytes(halfState)
                    val integer = toshibaAcBytes(integerState)
                    assertEquals(integer.take(12), half.take(12))
                    assertEquals(integer[13], half[13])
                    assertEquals(integer[15], half[15])
                    assertEquals(integer[16], half[16])
                    if (mode == ToshibaAcMode.FAN) {
                        assertEquals(integer, half)
                        assertEquals(26.0, normalizeToshibaAcState(halfState).temperatureC, 0.0)
                    } else {
                        assertEquals(0x20, half[14])
                        assertEquals((integer[17] + 0x20) and 0xFF, half[17])
                    }
                    assertTrue(toshibaAcSignal(halfState).data.sumOf { it.toLong() } < 2_000_000L)
                }
            }
        }
        val desiredOff = ToshibaAcState(false, ToshibaAcMode.HEAT, 29.5, ToshibaAcFan.POWERFUL)
        assertEquals(desiredOff, normalizeToshibaAcState(desiredOff))
        assertEquals(toshibaAcBytes(ToshibaAcState()), toshibaAcBytes(desiredOff))
        assertEquals(ToshibaAcState(), identifyToshibaAcState(toshibaAcSignal(desiredOff)))
    }

    @Test
    fun strictIdentifierRejectsUnknownHalfFlagsOutOfRangeAndInconsistentChecksums() {
        val halfBytes = toshibaAcBytes(ToshibaAcState(power = true, temperatureC = 26.5))
        fun changedExtension(index: Int, value: Int, fixChecksum: Boolean = true): RemoSignal {
            val bytes = halfBytes.toMutableList().also { it[index] = value }
            if (fixChecksum) bytes[17] = bytes.subList(12, 17).sum() and 0xFF
            return nominalWaveform(bytes)
        }
        assertNull(identifyToshibaAcState(changedExtension(14, 0x21)))
        assertNull(identifyToshibaAcState(changedExtension(14, 0x40)))
        assertNull(identifyToshibaAcState(changedExtension(14, 0, fixChecksum = false)))
        assertNull(identifyToshibaAcState(changedExtension(15, 0x10))) // Unsupported 16 C flag.
        val aboveMax = toshibaAcBytes(ToshibaAcState(power = true, temperatureC = 30.0)).toMutableList()
        aboveMax[14] = 0x20
        aboveMax[17] = aboveMax.subList(12, 17).sum() and 0xFF
        assertNull(identifyToshibaAcState(nominalWaveform(aboveMax)))
        val fanWithHalfFlag = toshibaAcBytes(ToshibaAcState(power = true, mode = ToshibaAcMode.FAN)).toMutableList()
        fanWithHalfFlag[14] = 0x20
        fanWithHalfFlag[17] = fanWithHalfFlag.subList(12, 17).sum() and 0xFF
        assertNull(identifyToshibaAcState(nominalWaveform(fanWithHalfFlag)))
    }

    /** Exact nominal framing around independently supplied logical bytes, including invalid ones. */
    private fun nominalWaveform(bytes: List<Int>): RemoSignal = RemoSignal("us", 38, buildList {
        bytes.chunked(6).forEachIndexed { segmentIndex, segment ->
            add(4598); add(4631)
            segment.forEach { byte -> (7 downTo 0).forEach { bit -> add(592); add(if (byte and (1 shl bit) == 0) 592 else 1708) } }
            add(592); add(if (segmentIndex == bytes.size / 6 - 1) 109455 else 5485)
        }
    })

    private fun state(mode: ToshibaAcMode, temp: Int, fan: ToshibaAcFan = ToshibaAcFan.AUTO) =
        ToshibaAcState(true, mode, temp, fan)
    private fun hex(value: String): List<Int> = value.split(' ').map { it.toInt(16) }
}
