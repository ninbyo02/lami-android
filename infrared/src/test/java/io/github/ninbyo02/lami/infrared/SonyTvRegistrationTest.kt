package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.*
import org.junit.Test

class SonyTvRegistrationTest {
    @Test
    fun bulkRegistrationIsCompleteAndIdempotent() {
        var ids = 0
        val first = appendSonyTvActions(emptyList()) { "key-${++ids}" }
        assertEquals(56, first.addedCount)
        assertEquals(0, first.skippedCount)
        assertEquals(56, first.actions.map { it.id }.distinct().size)
        first.actions.forEach {
            assertEquals(IrSignalSource.SONY_TV_COMPATIBLE, it.signalSource)
            assertEquals(IrPlaybackMode.ORIGINAL, it.playbackMode)
            assertNull(it.transmitFrequencyKhz)
        }
        assertEquals(SONY_TV_OPERATIONS.toSet(), first.actions.mapNotNull(::identifySonyTvAction).toSet())
        val second = appendSonyTvActions(first.actions) { error("Repeated registration must not allocate IDs") }
        assertEquals(first.actions, second.actions)
        assertEquals(0, second.addedCount)
        assertEquals(56, second.skippedCount)
    }

    @Test
    fun successfulMeasuredPowerIsRetainedVerbatimAndReusedWithoutNameMatching() {
        // Exact 39 kHz/161-interval power capture from the user's successful direct-phone action.
        val raw = javaClass.getResourceAsStream("/remo/sony-tv-power-capture.json")!!
            .bufferedReader().use { RemoSignal.parse(it.readText()) }
        val existing = IrRemoteAction("af93354b-dd84-48bd-a8f1-0de7972a9c71", "いつもの電源", raw,
            IrPlaybackMode.SHORT_PRESS)
        val original = raw.toJson()
        assertEquals(SonyTvOperation.POWER, identifySonyTvAction(existing))
        var ids = 0
        val result = appendSonyTvActions(listOf(existing)) { "new-${++ids}" }
        assertEquals(55, result.addedCount)
        assertEquals(1, result.skippedCount)
        assertEquals(56, result.actions.size)
        assertSame(existing, result.actions.first())
        assertEquals(original, result.actions.first().signal.toJson())
        assertEquals(1, result.actions.count { identifySonyTvAction(it) == SonyTvOperation.POWER })
        assertEquals("いつもの電源", result.actions.first().name)
        assertNull(result.actions.first().transmitFrequencyKhz)
    }

    @Test
    fun generatedRenamesAndMeasuredVolumeAreReusedByVerifiedCommand() {
        val generated = generated("renamed", SonyTvOperation.HOME).copy(name = "いつものメニュー")
        val raw = javaClass.getResourceAsStream("/remo/sony-volume-up-capture.json")!!
            .bufferedReader().use { RemoSignal.parse(it.readText()) }
        val learned = IrRemoteAction("volume", "音量＋", raw, IrPlaybackMode.SHORT_PRESS)
        val before = listOf(generated, learned)
        val result = appendSonyTvActions(before, listOf(SonyTvOperation.HOME, SonyTvOperation.VOLUME_UP)) {
            error("Semantically equivalent commands must be reused")
        }
        assertEquals(before, result.actions)
        assertSame(generated, result.actions[0])
        assertSame(learned, result.actions[1])
        assertEquals(0, result.addedCount)
        assertEquals(2, result.skippedCount)
    }

    @Test
    fun frequencyOverrideDifferentBitsAndUnknownOrMisTaggedSignalsAreNotEquivalent() {
        val power = sonyTvSignal(SonyTvOperation.POWER)
        val normal = generated("normal", SonyTvOperation.POWER)
        val wrongBits = power.copy(data = power.data.take(52) + sonyTvSignal(SonyTvOperation.MUTE).data.take(26))
        val cases = listOf(
            normal.copy(transmitFrequencyKhz = 38),
            normal.copy(signal = power.copy(freq = 39)),
            normal.copy(signal = power.copy(data = power.data.toMutableList().apply { this[0] = 2399 })),
            normal.copy(signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE),
            normal.copy(signal = wrongBits, signalSource = IrSignalSource.LEARNED),
            normal.copy(signal = power.copy(data = power.data.take(52)), signalSource = IrSignalSource.LEARNED),
            normal.copy(signal = RemoSignal("us", 40, listOf(9000, 4500, 560)), signalSource = IrSignalSource.LEARNED),
        )
        cases.forEach { existing ->
            assertNull(identifySonyTvAction(existing))
            val result = appendSonyTvActions(listOf(existing), listOf(SonyTvOperation.POWER)) { "new" }
            assertEquals(1, result.addedCount)
            assertEquals(0, result.skippedCount)
            assertSame(existing, result.actions.first())
        }
        val explicitForty = normal.copy(signalSource = IrSignalSource.LEARNED,
            signal = power.copy(freq = 39), transmitFrequencyKhz = 40)
        assertEquals(SonyTvOperation.POWER, identifySonyTvAction(explicitForty))
    }

    @Test
    fun matchingNamesNeverReplaceExistingActionsAndNewNamesRemainUnique() {
        val unknown = RemoSignal("us", 40, listOf(9000, 4500, 560))
        val first = IrRemoteAction("old1", "電源", unknown)
        val second = IrRemoteAction("old2", "電源（Sony互換）", unknown)
        val before = listOf(first, second)
        val result = appendSonyTvActions(before, listOf(SonyTvOperation.POWER)) { "new" }
        assertEquals(before, result.actions.take(2))
        assertEquals("電源（Sony互換・2）", result.actions.last().name)
        assertEquals(1, result.addedCount)
    }

    @Test
    fun repeatedSelectionsAreAddedOnceAndInvalidIdsCannotMutateOriginals() {
        var ids = 0
        val operation = SonyTvOperation.POWER
        val result = appendSonyTvActions(emptyList(), listOf(operation, operation)) { "id-${++ids}" }
        assertEquals(1, result.addedCount)
        assertEquals(1, ids)
        val original = generated("same", SonyTvOperation.HOME)
        assertThrows(IllegalArgumentException::class.java) {
            appendSonyTvActions(listOf(original), listOf(operation)) { "same" }
        }
        assertThrows(IllegalArgumentException::class.java) {
            appendSonyTvActions(listOf(original), listOf(operation)) { " " }
        }
        assertThrows(IllegalArgumentException::class.java) {
            appendSonyTvActions(listOf(original, original), listOf(operation)) { "new" }
        }
        assertEquals(SonyTvOperation.HOME, identifySonyTvAction(original))
    }

    @Test
    fun sonyGeneratedSourceAndOriginalLearnedDataRoundTripThroughStorage() {
        val learned = IrRemoteAction("old", "古い学習", sonyTvSignal(SonyTvOperation.POWER).copy(freq = 39))
        val generated = generated("generated", SonyTvOperation.HULU)
        val devices = listOf(IrRemoteDevice("tv", "テレビ", "テレビ", listOf(learned, generated)))
        val encoded = InfraredRemoteJson.encode(devices)
        assertEquals(devices, InfraredRemoteJson.decode(encoded))
        assertTrue(encoded.contains("SONY_TV_COMPATIBLE"))
        assertFalse(encoded.contains("LEARNED"))
    }

    private fun generated(id: String, operation: SonyTvOperation) = IrRemoteAction(
        id, operation.displayName, sonyTvSignal(operation), IrPlaybackMode.ORIGINAL,
        signalSource = IrSignalSource.SONY_TV_COMPATIBLE,
    )
}
