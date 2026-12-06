package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.*
import org.junit.Test

class ToshibaAcAuxProtocolTest {
    @Test fun fiveDirectionCommandsMatchUserParametersAndRelatedAuthoredPositionVectors() {
        val expected = listOf("C9 36 F5 0A 2A D5", "C9 36 F5 0A 2B D4", "C9 36 F5 0A 2C D3", "C9 36 F5 0A 2D D2", "C9 36 F5 0A 2E D1")
        ToshibaAcDirection.values().forEachIndexed { index, direction ->
            val signal = toshibaAcDirectionSignal(direction)
            assertEquals(hex(expected[index]) + hex(expected[index]), bytes(signal))
            assertEquals(38, signal.freq)
            assertEquals(200, signal.data.size)
            assertEquals(5485, signal.data[99])
            assertEquals(109455, signal.data.last())
            assertTrue(signal.data.all { it > 0 })
            assertTrue(signal.data.sumOf { it.toLong() } < 2_000_000)
        }
        // These exact logical bytes occur in the original local raw captures, not normalized
        // copies of them: HIGH=85589..., MIDDLE=e366..., LOW=d137..., BOTTOM=f10c....
        assertEquals(hex("C9 36 F5 0A 2B D4"), bytes(toshibaAcDirectionSignal(ToshibaAcDirection.HIGH)).take(6))
        assertEquals(hex("C9 36 F5 0A 2D D2"), bytes(toshibaAcDirectionSignal(ToshibaAcDirection.LOW)).take(6))
    }

    @Test fun requestedDirectionCyclesFromUnknownThroughFivePositionsWithoutInferringFeedback() {
        assertEquals(ToshibaAcDirection.TOP, nextToshibaAcDirection(null))
        assertEquals(listOf("上端", "上", "中央", "下", "下端"), ToshibaAcDirection.values().map { it.label })
        var value: ToshibaAcDirection? = null
        val cycle = (0 until 10).map { value = nextToshibaAcDirection(value); value }
        assertEquals(ToshibaAcDirection.values().toList() + ToshibaAcDirection.values().toList(), cycle)
    }

    @Test fun timerDomainRejectsInvalidMinutesAndRetainsExplicitDisabledOrSimultaneousSelections() {
        val allowed = allowedMinutes()
        allowed.forEach { minutes ->
            assertEquals(minutes, ToshibaAcTimerSelection(onMinutes = minutes).onMinutes)
            assertEquals(minutes, ToshibaAcTimerSelection(offMinutes = minutes).offMinutes)
            assertEquals(ToshibaAcTimerSelection(minutes, minutes), ToshibaAcTimerSelection().copy(onMinutes = minutes, offMinutes = minutes))
        }
        assertEquals(ToshibaAcTimerSelection(null, null), ToshibaAcTimerSelection())
        listOf(Int.MIN_VALUE, -30, 0, 15, 31, 610, 630, 990, 1441, Int.MAX_VALUE).forEach { minutes ->
            assertThrows(IllegalArgumentException::class.java) { ToshibaAcTimerSelection(onMinutes = minutes) }
            assertThrows(IllegalArgumentException::class.java) { ToshibaAcTimerSelection(offMinutes = minutes) }
            assertThrows(IllegalArgumentException::class.java) { nextToshibaAcTimerMinutes(minutes) }
        }
    }

    @Test fun timerCycleHasTheOfficialNinePointFiveTenElevenAndTwentyFourHourBoundaries() {
        var current: Int? = null
        val observed = (0 until 35).map { current = nextToshibaAcTimerMinutes(current); current }
        val expected: List<Int?> = allowedMinutes()
        assertEquals(expected + listOf<Int?>(null), observed)
        assertEquals(600, nextToshibaAcTimerMinutes(570))
        assertEquals(660, nextToshibaAcTimerMinutes(600))
        assertNull(nextToshibaAcTimerMinutes(1440))
        assertEquals(30, nextToshibaAcTimerMinutes(null))
    }

    @Test fun userTimerCapturesMatchAllEighteenBytesIncludingTheirActualCombinedReservations() {
        // Independently decoded local captures: aux implementation artifact, 2026-11-08.
        // The original collection labels say cooling26/auto/1h; decoded operating fields
        // instead match heating27/quiet, and OFF captures retain the previous ON1.5h field.
        val state = ToshibaAcState(true, ToshibaAcMode.HEAT, 27, ToshibaAcFan.QUIET)
        val examples = listOf(
            ToshibaAcTimerSelection(onMinutes = 30) to "C2 3D FF 00 9F 81",
            ToshibaAcTimerSelection(onMinutes = 60) to "C2 3D FF 00 9F 83",
            ToshibaAcTimerSelection(onMinutes = 90) to "C2 3D FF 00 9F 85",
            ToshibaAcTimerSelection(onMinutes = 90, offMinutes = 60) to "C2 3D E3 1C 9C 85",
            ToshibaAcTimerSelection(onMinutes = 90, offMinutes = 120) to "C2 3D E7 18 9C 85",
            ToshibaAcTimerSelection(onMinutes = 90, offMinutes = 150) to "C2 3D E9 16 9C 85",
            ToshibaAcTimerSelection(onMinutes = 90, offMinutes = 180) to "C2 3D EB 14 9C 85",
        )
        examples.forEach { (selection, payload) ->
            assertEquals(hex("$payload $payload D5 01 00 00 00 D6"), bytes(toshibaAcTimerSignal(state, selection)))
        }
        assertEquals(hex("C2 3D FF 00 9C 63 C2 3D FF 00 9C 63 D5 01 00 00 00 D6"),
            bytes(toshibaAcTimerSignal(state, ToshibaAcTimerSelection())))
    }

    @Test fun relatedPrimaryOnTimerVectorsMatchAcrossTheScheduleRange() {
        // RG10A author's numeric payload vectors, prefix adapted B2/4D→C2/3D. Footer uses
        // verified 60% fan3C; spreadsheet prose has C3 typos in several footer cells.
        val state = ToshibaAcState(true, ToshibaAcMode.COOL, 25, ToshibaAcFan.MEDIUM)
        val cases = listOf(30 to "81", 60 to "83", 90 to "85", 570 to "A5", 600 to "A7", 660 to "AB", 1440 to "DF")
        cases.forEach { (minutes, lastByte) ->
            val payload = "C2 3D 5F A0 C3 $lastByte"
            assertEquals(hex("$payload $payload D5 3C 00 00 00 11"), bytes(toshibaAcTimerSignal(state, ToshibaAcTimerSelection(onMinutes = minutes))))
        }
    }

    @Test fun relatedPrimaryOffVectorsDistinguishEightHourBanksFromTheDisabledSentinel() {
        val state = ToshibaAcState(true, ToshibaAcMode.COOL, 25, ToshibaAcFan.MEDIUM)
        val cases = listOf(
            30 to "C2 3D 41 BE C0 FF", 60 to "C2 3D 43 BC C0 FF", 480 to "C2 3D 5F A0 C0 FF",
            510 to "C2 3D 41 BE C1 FF", 570 to "C2 3D 45 BA C1 FF", 600 to "C2 3D 47 B8 C1 FF",
            660 to "C2 3D 4B B4 C1 FF", 960 to "C2 3D 5F A0 C1 FF",
            1440 to "C2 3D 5F A0 C2 FF",
        )
        cases.forEach { (minutes, payload) ->
            assertEquals(hex("$payload $payload D5 3C 00 00 00 11"), bytes(toshibaAcTimerSignal(state, ToshibaAcTimerSelection(offMinutes = minutes))))
        }
    }

    @Test fun relatedPrimarySimultaneousTimerVectorsAndIndependentRg36RawFieldsAgree() {
        val medium = ToshibaAcState(true, ToshibaAcMode.COOL, 25, ToshibaAcFan.MEDIUM)
        val auto = medium.copy(fan = ToshibaAcFan.AUTO)
        val both = ToshibaAcTimerSelection(onMinutes = 30, offMinutes = 90)
        assertEquals(hex("C2 3D 45 BA C0 81 C2 3D 45 BA C0 81 D5 3C 00 00 00 11"), bytes(toshibaAcTimerSignal(medium, both)))
        assertEquals(hex("C2 3D A5 5A C0 81 C2 3D A5 5A C0 81 D5 66 00 00 00 3B"), bytes(toshibaAcTimerSignal(auto, both)))
        // Issue1694 original RG36B4 raw has 12 bytes rather than the Toshiba extension.
        val heat = ToshibaAcState(true, ToshibaAcMode.HEAT, 21, ToshibaAcFan.AUTO)
        listOf(420 to "C2 3D BF 40 6F 1B", 780 to "C2 3D BF 40 6F 33").forEach { (minutes, payload) ->
            assertEquals(hex("$payload $payload"), bytes(toshibaAcTimerSignal(heat, ToshibaAcTimerSelection(onMinutes = minutes))).take(12))
        }
        listOf(420 to "C2 3D BB 44 6C 7F", 780 to "C2 3D B3 4C 6D 7F").forEach { (minutes, payload) ->
            assertEquals(hex("$payload $payload"), bytes(toshibaAcTimerSignal(heat, ToshibaAcTimerSelection(offMinutes = minutes))).take(12))
        }
    }

    @Test fun stoppedSettingsOnlyAllowTimersContainingAnExplicitFutureOnRequest() {
        val stopped = ToshibaAcState(false, ToshibaAcMode.HEAT, 27.5, ToshibaAcFan.QUIET)
        assertThrows(IllegalArgumentException::class.java) { toshibaAcTimerSignal(stopped, ToshibaAcTimerSelection()) }
        assertThrows(IllegalArgumentException::class.java) { toshibaAcTimerSignal(stopped, ToshibaAcTimerSelection(offMinutes = 60)) }
        listOf(ToshibaAcTimerSelection(onMinutes = 60), ToshibaAcTimerSelection(onMinutes = 60, offMinutes = 120)).forEach { selection ->
            assertEquals(toshibaAcTimerSignal(stopped.copy(power = true), selection), toshibaAcTimerSignal(stopped, selection))
        }
        assertFalse(stopped.power)
        assertEquals(27.5, stopped.temperatureC, 0.0)
    }

    @Test fun allAllowedPairsAreDistinctReservationsWithNoOffSentinelAliases() {
        val state = ToshibaAcState(true, ToshibaAcMode.COOL, 26, ToshibaAcFan.AUTO)
        val options = listOf<Int?>(null) + allowedMinutes()
        val logicalMessages = HashSet<List<Int>>()
        options.forEach { on -> options.forEach { off ->
            val selection = ToshibaAcTimerSelection(on, off)
            val message = bytes(toshibaAcTimerSignal(state, selection))
            assertTrue("Alias $on/$off", logicalMessages.add(message))
            if (on != null || off != null) {
                val onCode = message[5] and 0x7F
                val offCode = ((message[4] and 3) shl 5) or (message[2] and 31)
                assertEquals(on, if (onCode == 127) null else (onCode + 1) * 15)
                assertEquals(off, if (offCode == 127) null else (offCode + 1) * 15)
                assertEquals(message[4] and 0x80, message[5] and 0x80)
                assertNull(identifyToshibaAcState(toshibaAcTimerSignal(state, selection)))
            }
        } }
        assertEquals(35 * 35, logicalMessages.size)
    }

    @Test fun extensionHalfDegreesModesFansAndNormalStopSignalsRemainUnchanged() {
        ToshibaAcMode.values().forEach { mode -> ToshibaAcFan.values().forEach { fan ->
            listOf(17.0, 17.5, 26.5, 30.0).forEach { temperature ->
                val state = normalizeToshibaAcState(ToshibaAcState(true, mode, temperature, fan))
                val baseline = toshibaAcSignal(state)
                val baselineBytes = toshibaAcBytes(state)
                assertEquals(baseline, toshibaAcTimerSignal(state, ToshibaAcTimerSelection()))
                listOf(ToshibaAcTimerSelection(onMinutes = 60), ToshibaAcTimerSelection(offMinutes = 600),
                    ToshibaAcTimerSelection(onMinutes = 570, offMinutes = 1440)).forEach { selection ->
                    val signal = toshibaAcTimerSignal(state, selection)
                    val message = bytes(signal)
                    assertEquals(baselineBytes.subList(12, 18), message.subList(12, 18))
                    assertEquals(message.take(6), message.subList(6, 12))
                    assertEquals(0xFF, message[0] xor message[1])
                    assertEquals(0xFF, message[2] xor message[3])
                    assertEquals(message.subList(12, 17).sum() and 0xFF, message[17])
                    assertEquals(38, signal.freq)
                    assertEquals(300, signal.data.size)
                    assertTrue(signal.data.all { it > 0 })
                    assertTrue(signal.data.sumOf { it.toLong() } < 2_000_000)
                }
                assertEquals(baseline, toshibaAcSignal(state))
                assertEquals(200, toshibaAcSignal(state.copy(power = false)).data.size)
            }
        } }
    }

    private fun allowedMinutes() = listOf(30, 60, 90, 120, 150, 180, 210, 240, 270, 300, 330, 360,
        390, 420, 450, 480, 510, 540, 570, 600, 660, 720, 780, 840, 900, 960, 1020, 1080,
        1140, 1200, 1260, 1320, 1380, 1440)

    /** Independent nominal waveform reader used only to compare full fixed logical vectors. */
    private fun bytes(signal: RemoSignal): List<Int> {
        assertEquals("us", signal.format)
        assertTrue(signal.data.size == 200 || signal.data.size == 300)
        return buildList {
            for (start in signal.data.indices step 100) {
                assertEquals(4598, signal.data[start]); assertEquals(4631, signal.data[start + 1])
                repeat(6) { byte ->
                    var value = 0
                    repeat(8) { bit ->
                        val offset = start + 2 + (byte * 8 + bit) * 2
                        assertEquals(592, signal.data[offset])
                        value = (value shl 1) or when (signal.data[offset + 1]) {
                            592 -> 0
                            1708 -> 1
                            else -> error("Invalid generated bit")
                        }
                    }
                    add(value)
                }
                assertEquals(592, signal.data[start + 98])
                assertEquals(if (start + 100 == signal.data.size) 109455 else 5485, signal.data[start + 99])
            }
        }
    }
    private fun hex(value: String): List<Int> = value.split(' ').map { it.toInt(16) }
}
