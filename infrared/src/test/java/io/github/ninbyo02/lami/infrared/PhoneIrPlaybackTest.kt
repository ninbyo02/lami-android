package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneIrPlaybackTest {
    private val actualPhone = PhoneIrCapabilities(true,
        listOf(30_000..30_000, 33_000..33_000, 36_000..36_000, 38_000..38_000,
            40_000..40_000, 56_000..56_000))

    @Test
    fun realSonyCaptureUsesNominalCarrierAndThreePeriodsWithoutChangingStoredSignal() {
        val raw = sonyCapture()
        val originalJson = raw.toJson()
        val action = action(raw)

        val playback = phonePlaybackSignal(action, actualPhone)

        assertEquals(40, playback.freq)
        assertEquals(78, playback.data.size)
        assertEquals(135_000L, playback.data.sumOf { it.toLong() })
        assertTrue(playback.data.all { it > 0 })
        assertEquals(originalJson, action.signal.toJson())
        assertEquals(39, raw.freq)
        assertEquals(157, raw.data.size)
    }

    @Test
    fun recognizedSonyUsesNominalFortyOnlyWhenSupported() {
        val raw = sonyCapture().copy(freq = 36)
        assertEquals(40, phonePlaybackSignal(action(raw), actualPhone).freq)

        val onlyThirtySix = PhoneIrCapabilities(true, listOf(36_000..36_000))
        val playback = phonePlaybackSignal(action(raw), onlyThirtySix)
        assertEquals(36, playback.freq)
        assertEquals(135_000L, playback.data.sumOf { it.toLong() })
        assertEquals(36, raw.freq)
    }

    @Test
    fun unknownThirtySevenNeverAutomaticallyUsesNearbySupportedCarrier() {
        val raw = unknown(37)
        val error = assertThrows(PhoneIrException::class.java) {
            phonePlaybackSignal(action(raw), actualPhone)
        }

        assertTrue(error.message.orEmpty().contains("37 kHz"))
        assertTrue(error.message.orEmpty().contains("送信周波数を設定"))
        assertEquals(37, raw.freq)
        assertEquals(listOf(9_000, 4_500, 560, 560, 560), raw.data)
    }

    @Test
    fun explicitSupportedCarrierWorksForUnknownWaveformWithoutChangingOriginal() {
        val raw = unknown(37)
        val playback = phonePlaybackSignal(action(raw).copy(transmitFrequencyKhz = 38), actualPhone)

        assertEquals(38, playback.freq)
        assertEquals(raw.data, playback.data)
        assertEquals(37, raw.freq)
    }

    @Test
    fun explicitCarrierTakesPriorityOverSonyNominalCarrier() {
        val raw = sonyCapture()
        val playback = phonePlaybackSignal(action(raw).copy(transmitFrequencyKhz = 38), actualPhone)

        assertEquals(38, playback.freq)
        assertEquals(78, playback.data.size)
        assertEquals(39, raw.freq)
    }

    @Test
    fun unavailableExplicitCarrierRejectsWithoutTryingAnotherCarrier() {
        val capabilities = PhoneIrCapabilities(true, listOf(38_000..38_000))
        val raw = unknown(38)
        val error = assertThrows(PhoneIrException::class.java) {
            phonePlaybackSignal(action(raw).copy(transmitFrequencyKhz = 40), capabilities)
        }
        assertTrue(error.message.orEmpty().contains("40 kHz"))
        assertEquals(38, raw.freq)
    }

    @Test
    fun originalModeKeepsEntireWaveformWhileRecognizedSonyStillUsesNominalCarrier() {
        val raw = sonyCapture()
        val playback = phonePlaybackSignal(action(raw).copy(playbackMode = IrPlaybackMode.ORIGINAL), actualPhone)

        assertEquals(40, playback.freq)
        assertEquals(raw.data, playback.data)
        assertEquals(157, playback.data.size)
    }

    @Test
    fun supportedUnknownCarrierAndTimingsRemainExact() {
        val raw = unknown(38)
        val playback = phonePlaybackSignal(action(raw), actualPhone)

        assertEquals(raw, playback)
        assertEquals(38, playback.freq)
    }

    @Test
    fun retainsCapabilityAndTimingErrorsWithoutMisleadingCarrierHint() {
        val noService = PhoneIrCapabilities(true, emptyList(), "赤外線サービスに接続できません。")
        assertEquals(noService.problem, assertThrows(PhoneIrException::class.java) {
            phonePlaybackSignal(action(unknown(37)), noService)
        }.message)
        val zeroInterval = unknown(38).copy(data = listOf(9_000, 560, 0))
        val error = assertThrows(PhoneIrException::class.java) {
            phonePlaybackSignal(action(zeroInterval), actualPhone)
        }
        assertTrue(error.message.orEmpty().contains("先頭・末尾に 0"))
        assertTrue(!error.message.orEmpty().contains("送信周波数を設定"))
    }

    @Test
    fun panasonicCapturesWithExplicitCarrierKeepTheCompletePhysicalTimelineAndStoredRawData() {
        listOf("full", "usual").forEach { button ->
            val raw = panasonicCapture(button)
            val storedJson = raw.toJson()
            IrPlaybackMode.entries.forEach { mode ->
                val playback = phonePlaybackSignal(action(raw).copy(
                    playbackMode = mode, transmitFrequencyKhz = 36), actualPhone)

                assertEquals(36, playback.freq)
                assertTrue(playback.data.all { it > 0 })
                // Each fixture has one zero-length mark separating two long OFF intervals.
                assertEquals(raw.data.size - 2, playback.data.size)
                assertEquals(raw.data.sumOf { it.toLong() }, playback.data.sumOf { it.toLong() })
                assertEquals(raw.data.filterIndexed { index, value -> index % 2 == 0 && value == 65_535 }.size,
                    playback.data.filterIndexed { index, value -> index % 2 == 0 && value == 65_535 }.size)
                assertSameTimeline(raw.data, playback.data)
                assertEquals(storedJson, raw.toJson())
            }
        }
    }

    @Test
    fun panasonicMeasuredCarriersStillRequireAnExplicitSupportedCarrier() {
        listOf("full", "usual").forEach { button ->
            val raw = panasonicCapture(button)
            val error = assertThrows(PhoneIrException::class.java) {
                phonePlaybackSignal(action(raw), actualPhone)
            }
            assertTrue(error.message.orEmpty().contains("${raw.freq} kHz"))
            assertTrue(error.message.orEmpty().contains("送信設定"))
            assertTrue(error.message.orEmpty().contains("互換ボタン"))
        }
    }

    @Test
    fun playbackWaveformCannotMutateTheLearnedPattern() {
        val source = mutableListOf(9_000, 4_500, 560)
        val raw = RemoSignal("us", 38, source)
        val playback = phonePlaybackSignal(action(raw), actualPhone)
        source[0] = 100

        assertEquals(listOf(9_000, 4_500, 560), playback.data)
        assertThrows(UnsupportedOperationException::class.java) {
            (playback.data as MutableList<Int>)[0] = 200
        }
    }

    private fun action(signal: RemoSignal) = IrRemoteAction("action", "操作", signal)
    private fun unknown(frequency: Int) = RemoSignal("us", frequency, listOf(9_000, 4_500, 560, 560, 560))
    private fun sonyCapture() = javaClass.getResourceAsStream("/remo/sony-volume-up-capture.json")!!
        .bufferedReader().use { RemoSignal.parse(it.readText()) }
    private fun panasonicCapture(button: String) = javaClass.getResourceAsStream("/remo/panasonic-hk9488-$button-capture.json")!!
        .bufferedReader().use { RemoSignal.parse(it.readText()) }

    /** Compare the emitted ON/OFF state over every interval of either timeline. */
    private fun assertSameTimeline(captured: List<Int>, playback: List<Int>) {
        fun boundaries(pattern: List<Int>): List<Long> = pattern.runningFold(0L) { time, duration -> time + duration }
        fun stateAt(pattern: List<Int>, time: Long): Boolean {
            var end = 0L
            pattern.forEachIndexed { index, duration ->
                end += duration
                if (time < end) return index % 2 == 0
            }
            error("Time must be inside the waveform")
        }
        val capturedBoundaries = boundaries(captured)
        val playbackBoundaries = boundaries(playback)
        assertEquals(capturedBoundaries.last(), playbackBoundaries.last())
        val total = capturedBoundaries.last()
        (capturedBoundaries + playbackBoundaries).filter { it < total }.distinct().forEach { time ->
            assertEquals("IR state at $time us", stateAt(captured, time), stateAt(playback, time))
        }
    }
}
