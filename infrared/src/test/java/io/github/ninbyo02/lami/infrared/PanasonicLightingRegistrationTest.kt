package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.*
import org.junit.Test

class PanasonicLightingRegistrationTest {
    @Test
    fun addingDailyOperationsTwiceIsIdempotentAndDoesNotGenerateMoreIds() {
        var ids = 0
        val first = appendPanasonicLightingActions(emptyList(), PANASONIC_LIGHTING_DAILY_OPERATIONS,
            1, 38) { "new-${++ids}" }
        assertEquals(7, first.addedCount)
        assertEquals(0, first.skippedCount)
        assertEquals(7, first.actions.size)
        assertEquals(7, first.actions.map { it.id }.distinct().size)
        first.actions.forEach { action ->
            assertEquals(IrPlaybackMode.ORIGINAL, action.playbackMode)
            assertEquals(IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE, action.signalSource)
            assertNull(action.transmitFrequencyKhz)
        }
        val second = appendPanasonicLightingActions(first.actions, PANASONIC_LIGHTING_DAILY_OPERATIONS,
            1, 38) { error("A repeated registration must not allocate another ID") }
        assertEquals(first.actions, second.actions)
        assertEquals(0, second.addedCount)
        assertEquals(7, second.skippedCount)
        assertEquals(7, ids)
    }

    @Test
    fun renamedSuccessfulFullOnAndFrequencyOverrideAreKeptAsExistingOperations() {
        val working = compatible("existing", PanasonicLightingOperation.FULL_ON, 2, 38)
            .copy(name = "いつもの全点灯", transmitFrequencyKhz = 36)
        val before = working.signal.toJson()
        val registered = appendPanasonicLightingActions(listOf(working),
            listOf(PanasonicLightingOperation.FULL_ON), 2, 36) { error("Duplicate operation") }
        assertEquals(listOf(working), registered.actions)
        assertSame(working, registered.actions.single())
        assertEquals(0, registered.addedCount)
        assertEquals(1, registered.skippedCount)
        assertEquals(before, working.signal.toJson())
        assertEquals(PanasonicLightingSettings(2, 36), preferredPanasonicLightingSettings(listOf(working)))

        // A different effective frequency is a different trial; the working command remains intact.
        val alternative = appendPanasonicLightingActions(listOf(working),
            listOf(PanasonicLightingOperation.FULL_ON), 2, 38) { "alternative" }
        assertEquals(1, alternative.addedCount)
        assertSame(working, alternative.actions.first())
        assertEquals(38, alternative.actions.last().signal.freq)
    }

    @Test
    fun learnedNamesAndSignalsAreNeverReplacedByBulkRegistration() {
        val operation = PanasonicLightingOperation.FULL_ON
        val learned = IrRemoteAction("learned", operation.label,
            panasonicLightingSignal(operation, 1, 38), IrPlaybackMode.SHORT_PRESS)
        val otherName = IrRemoteAction("other", "${operation.label}（互換・CH1）",
            RemoSignal("us", 38, listOf(9000, 4500, 560)))
        val before = listOf(learned, otherName)
        val result = appendPanasonicLightingActions(before, listOf(operation), 1, 38) { "generated" }
        assertEquals(before, result.actions.take(2))
        assertSame(learned, result.actions[0])
        assertSame(otherName, result.actions[1])
        assertEquals(1, result.addedCount)
        assertEquals(0, result.skippedCount)
        assertEquals("${operation.label}（互換・CH1・2）", result.actions.last().name)
        assertFalse(result.actions.last().name.contains("kHz"))
    }

    @Test
    fun registeringAllDailyOperationsAddsOnlySixWhenFullOnIsAlreadyPresent() {
        val successful = compatible("full", PanasonicLightingOperation.FULL_ON, 1, 38)
            .copy(name = "全灯（互換・CH1・38 kHz）")
        var id = 0
        val result = appendPanasonicLightingActions(listOf(successful),
            PANASONIC_LIGHTING_DAILY_OPERATIONS, 1, 38) { "add-${++id}" }
        assertEquals(6, result.addedCount)
        assertEquals(1, result.skippedCount)
        assertSame(successful, result.actions.first())
        assertEquals(PANASONIC_LIGHTING_DAILY_OPERATIONS.toSet(), result.actions.map {
            identifyPanasonicLightingPreset(it.signal)!!.operation
        }.toSet())
    }

    @Test
    fun duplicateSelectionsAreHandledOnceAndConfigurationIsNeverImplicit() {
        val operation = PanasonicLightingOperation.OFF
        val result = appendPanasonicLightingActions(emptyList(), listOf(operation, operation, operation),
            3, 38) { "only" }
        assertEquals(1, result.addedCount)
        assertEquals(0, result.skippedCount)
        assertEquals(1, result.actions.size)
        assertEquals(operation, identifyPanasonicLightingPreset(result.actions.single().signal)!!.operation)
        assertFalse(PANASONIC_LIGHTING_DAILY_OPERATIONS.contains(PanasonicLightingOperation.CHANNEL_CONFIRM))
        assertTrue(PANASONIC_LIGHTING_DAILY_OPERATIONS.none { it.isConfiguration })
        assertEquals(7, PANASONIC_LIGHTING_DAILY_OPERATIONS.distinct().size)

        val explicit = appendPanasonicLightingActions(emptyList(),
            listOf(PanasonicLightingOperation.CHANNEL_CONFIRM), 3, 38) { "configuration" }
        assertEquals(PanasonicLightingOperation.CHANNEL_CONFIRM,
            identifyPanasonicLightingPreset(explicit.actions.single().signal)!!.operation)
    }

    @Test
    fun preferredSettingsFavorRecognizableFullOnAndIgnoreLearnedOrInvalidCandidates() {
        val other = compatible("off", PanasonicLightingOperation.OFF, 3, 36)
        val full = compatible("full", PanasonicLightingOperation.FULL_ON, 1, 38)
        val learned = full.copy(id = "learned", signalSource = IrSignalSource.LEARNED)
        val malformed = full.copy(id = "bad", signal = RemoSignal("us", 38, listOf(9000, 4500, 560)))
        val unsupported = full.copy(id = "unsupported", transmitFrequencyKhz = 40)
        assertNull(preferredPanasonicLightingSettings(listOf(learned, malformed, unsupported)))
        assertEquals(PanasonicLightingSettings(1, 38),
            preferredPanasonicLightingSettings(listOf(other, full)))
        assertEquals(PanasonicLightingSettings(3, 36), preferredPanasonicLightingSettings(listOf(other)))
    }

    @Test
    fun invalidSettingsAndIdsCannotProduceAnInvalidRegistration() {
        val operation = PanasonicLightingOperation.FULL_ON
        for (channel in listOf(-1, 0, 4)) assertThrows(IllegalArgumentException::class.java) {
            appendPanasonicLightingActions(emptyList(), listOf(operation), channel, 38)
        }
        for (frequency in listOf(0, 34, 35, 37, 40)) assertThrows(IllegalArgumentException::class.java) {
            appendPanasonicLightingActions(emptyList(), listOf(operation), 1, frequency)
        }
        val original = compatible("same-id", operation, 1, 38)
        assertThrows(IllegalArgumentException::class.java) {
            appendPanasonicLightingActions(listOf(original), listOf(PanasonicLightingOperation.OFF),
                1, 38) { original.id }
        }
        assertThrows(IllegalArgumentException::class.java) {
            appendPanasonicLightingActions(emptyList(), listOf(operation), 1, 38) { " " }
        }
        assertEquals("same-id", original.id)
        assertEquals(operation, identifyPanasonicLightingPreset(original.signal)!!.operation)
    }

    private fun compatible(id: String, operation: PanasonicLightingOperation, channel: Int, frequency: Int) =
        IrRemoteAction(id, operation.label, panasonicLightingSignal(operation, channel, frequency),
            IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
}
