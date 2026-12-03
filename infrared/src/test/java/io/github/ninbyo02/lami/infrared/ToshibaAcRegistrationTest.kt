package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.*
import org.junit.Test

class ToshibaAcRegistrationTest {
    @Test
    fun sixCompleteStatePresetsAreIdempotentAndDoNotAllocateIdsAgain() {
        var allocated = 0
        val registered = appendToshibaAcActions(emptyList()) { "preset-${++allocated}" }
        assertEquals(6, registered.addedCount)
        assertEquals(0, registered.skippedCount)
        assertEquals(6, registered.actions.map { it.id }.distinct().size)
        assertEquals(TOSHIBA_AC_PRESET_STATES.map { it.state }, registered.actions.map {
            identifyToshibaAcState(it.signal)
        })
        registered.actions.forEach {
            assertEquals(IrSignalSource.TOSHIBA_AC_COMPATIBLE, it.signalSource)
            assertEquals(IrPlaybackMode.ORIGINAL, it.playbackMode)
            assertEquals(38, it.signal.frequencyKhz)
            assertNull(it.transmitFrequencyKhz)
        }
        val again = appendToshibaAcActions(registered.actions) { error("A repeated registration allocated another ID") }
        assertEquals(registered.actions, again.actions)
        assertEquals(0, again.addedCount)
        assertEquals(6, again.skippedCount)
        assertEquals(6, allocated)
    }

    @Test
    fun presetsHaveExplicitFixedSettingsWithoutTimersSwingsOrRelativeCommands() {
        val presets = TOSHIBA_AC_PRESET_STATES
        assertEquals(listOf("停止", "冷房26℃", "暖房22℃", "除湿26℃", "自動26℃", "送風"), presets.map { it.name })
        assertEquals(1, presets.count { !it.state.power })
        assertEquals(ToshibaAcState(), presets.single { !it.state.power }.state)
        assertEquals(listOf(ToshibaAcMode.COOL, ToshibaAcMode.HEAT, ToshibaAcMode.DRY,
            ToshibaAcMode.AUTO, ToshibaAcMode.FAN), presets.filter { it.state.power }.map { it.state.mode })
        assertEquals(listOf(26.0, 22.0, 26.0, 26.0, 26.0), presets.filter { it.state.power }.map { it.state.temperatureC })
        assertTrue(presets.all { it.state.fan == ToshibaAcFan.AUTO })
        assertTrue(presets.none { it.name.contains("タイマー") || it.name.contains("スイング") || it.name.contains("温度上") })
    }

    @Test
    fun learnedLookalikesAndNameCollisionsAreRetainedInsteadOfReusedOrOverwritten() {
        val stop = TOSHIBA_AC_PRESET_STATES.first()
        val learned = IrRemoteAction("learned", stop.name, toshibaAcSignal(stop.state), IrPlaybackMode.SHORT_PRESS)
        val collision = IrRemoteAction("collision", "${stop.name}（東芝互換）", RemoSignal("us", 38, listOf(1000, 500, 500)))
        val before = listOf(learned, collision)
        val beforeJson = before.map { it.signal.toJson() }
        var ids = 0
        val registered = appendToshibaAcActions(before) { "added-${++ids}" }
        assertEquals(6, registered.addedCount)
        assertEquals(0, registered.skippedCount)
        assertEquals(before, registered.actions.take(before.size))
        assertSame(learned, registered.actions[0])
        assertSame(collision, registered.actions[1])
        assertEquals(beforeJson, before.map { it.signal.toJson() })
        assertEquals("停止（東芝互換・2）", registered.actions[2].name)
        assertEquals(registered.actions.size, registered.actions.map { it.name }.distinct().size)
    }

    @Test
    fun recognizedRenamedPresetsKeepTheirIdsSettingsAndOrder() {
        val first = appendToshibaAcActions(emptyList()).actions
        val reused = first[1].copy(name = "いつもの冷房", playbackMode = IrPlaybackMode.SHORT_PRESS, transmitFrequencyKhz = 38)
        val stop = first[0].copy(name = "停止済みプリセット")
        val old = listOf(reused, stop)
        var ids = 0
        val registered = appendToshibaAcActions(old) { "missing-${++ids}" }
        assertEquals(4, registered.addedCount)
        assertEquals(2, registered.skippedCount)
        assertSame(reused, registered.actions[0])
        assertSame(stop, registered.actions[1])
        assertEquals(old, registered.actions.take(2))
    }

    @Test
    fun sourceAloneMalformedSignalsAndDifferentEffectiveCarriersCannotSuppressPresets() {
        val normal = appendToshibaAcActions(emptyList()).actions[1]
        val malformed = normal.copy(id = "malformed", name = "ラベルだけの冷房", signal = RemoSignal("us", 38, listOf(4500, 4500, 500)))
        val wrongCarrier = normal.copy(id = "other-carrier", name = "別周波数の冷房", transmitFrequencyKhz = 40)
        val learned = normal.copy(id = "learned", name = "学習した冷房", signalSource = IrSignalSource.LEARNED)
        var ids = 0
        val registered = appendToshibaAcActions(listOf(malformed, wrongCarrier, learned)) { "add-${++ids}" }
        assertEquals(6, registered.addedCount)
        assertEquals(0, registered.skippedCount)
        assertEquals(listOf(malformed, wrongCarrier, learned), registered.actions.take(3))
    }

    @Test
    fun otherCompleteSettingsAndExistingDuplicatesRemainAvailableWithoutBeingRewritten() {
        val old = IrRemoteAction("other-temp", "冷房29℃", toshibaAcSignal(
            ToshibaAcState(power = true, mode = ToshibaAcMode.COOL, temperatureC = 29)),
            IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE)
        val existing = appendToshibaAcActions(emptyList()).actions
        val duplicate = existing[1].copy(id = "duplicate-cool", name = "もう一つの冷房26℃")
        val before = listOf(old) + existing + duplicate
        val registered = appendToshibaAcActions(before) { error("No preset is missing") }
        assertEquals(before, registered.actions)
        assertEquals(0, registered.addedCount)
        assertEquals(6, registered.skippedCount)
        assertSame(old, registered.actions.first())
        assertSame(duplicate, registered.actions.last())
    }

    @Test
    fun invalidNewOrExistingIdsAreRejectedWithoutChangingInputs() {
        val existing = appendToshibaAcActions(emptyList()).actions.first()
        assertThrows(IllegalArgumentException::class.java) { appendToshibaAcActions(listOf(existing, existing)) }
        assertThrows(IllegalArgumentException::class.java) { appendToshibaAcActions(listOf(existing.copy(id = " "))) }
        assertThrows(IllegalArgumentException::class.java) { appendToshibaAcActions(emptyList()) { " " } }
        assertThrows(IllegalArgumentException::class.java) { appendToshibaAcActions(listOf(existing)) { existing.id } }
        assertThrows(IllegalArgumentException::class.java) { appendToshibaAcActions(emptyList()) { "same" } }
        assertEquals("停止", existing.name)
        assertEquals(ToshibaAcState(), identifyToshibaAcState(existing.signal))
    }

    @Test
    fun generatedPresetsRoundTripWithModelAndDoNotChangeOtherDevicesOrOriginalSignals() {
        val original = IrRemoteAction("learned", "元のボタン", RemoSignal("us", 39, listOf(2400, 600, 1200)))
        val old = IrRemoteDevice("existing-tv", "テレビ", "テレビ", listOf(original), RemoteModel.SONY_RMF_TX400J.id)
        val ac = IrRemoteDevice("air-conditioner", "エアコン", "エアコン", appendToshibaAcActions(emptyList()).actions,
            RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val document = listOf(old, ac)
        val decoded = InfraredRemoteJson.decode(InfraredRemoteJson.encode(document))
        assertEquals(document, decoded)
        assertEquals(old, decoded.first())
        assertEquals(original.signal.toJson(), decoded.first().actions.single().signal.toJson())
        assertEquals(6, decoded.last().actions.size)
    }

    @Test
    fun existingHalfDegreeSettingDoesNotAliasTheIntegerPresetAndIsPreservedVerbatim() {
        val halfDegree = IrRemoteAction("half-degree", "冷房26.5℃", toshibaAcSignal(
            ToshibaAcState(power = true, temperatureC = 26.5)), IrPlaybackMode.ORIGINAL,
            signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE)
        var nextId = 0
        val registered = appendToshibaAcActions(listOf(halfDegree)) { "preset-${++nextId}" }
        assertEquals(6, registered.addedCount)
        assertEquals(0, registered.skippedCount)
        assertSame(halfDegree, registered.actions.first())
        assertEquals(ToshibaAcState(power = true, temperatureC = 26.5), identifyToshibaAcState(registered.actions.first().signal))
        assertEquals(ToshibaAcState(power = true, temperatureC = 26.0), identifyToshibaAcState(registered.actions[2].signal))
        val again = appendToshibaAcActions(registered.actions) { error("All fixed integer presets are present") }
        assertEquals(registered.actions, again.actions)
        assertEquals(0, again.addedCount)
        assertEquals(6, again.skippedCount)
    }
}
