package io.github.ninbyo02.lami.infrared

import org.junit.Assert.*
import org.junit.Test

class PanasonicLightingLayoutTest {
    @Test
    fun photographedLayoutKeepsThePowerPairRightHandRockerAndThreeBottomButtons() {
        val layout = remoteLayout(RemoteModel.PANASONIC_HK9488.id)!!
        assertEquals(RemoteModel.PANASONIC_HK9488, layout.model)
        assertEquals(listOf("lighting-power", "lighting-brighter", "lighting-dimmer", "lighting-daily"),
            layout.rows.map { it.id })
        assertEquals(listOf(PanasonicLightingOperation.PREFERRED_ON, PanasonicLightingOperation.OFF),
            positionedOperations(layout.rows[0]))
        assertEquals(listOf(null, PanasonicLightingOperation.BRIGHTER), positionedOperations(layout.rows[1]))
        assertEquals(listOf(null, PanasonicLightingOperation.DIMMER), positionedOperations(layout.rows[2]))
        assertTrue(layout.rows.subList(1, 3).all { it.kind == RemoteLayoutRowKind.BRIGHTNESS_ROCKER })
        assertEquals(listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.NIGHT_LIGHT,
            PanasonicLightingOperation.SLEEP_30), positionedOperations(layout.rows[3]))
        val keys = layout.rows.flatMap { it.keys }.filterNotNull()
        val operations = keys.filterIsInstance<RemoteLayoutKey.Panasonic>().map { it.operation }
        assertEquals(7, keys.size)
        assertEquals(PANASONIC_LIGHTING_DAILY_OPERATIONS.toSet(), operations.toSet())
        assertEquals(7, operations.distinct().size)
        assertFalse(keys.any { it === RemoteLayoutKey.VoiceInput || it is RemoteLayoutKey.Sony })
        assertFalse(PanasonicLightingOperation.CHANNEL_CONFIRM in operations)
        assertTrue(keys.filterIsInstance<RemoteLayoutKey.Panasonic>().all { it.label.isNotBlank() })
    }

    @Test
    fun assigningAndTransferringTheLayoutPreservesEveryExistingSignalAndAction() {
        val actions = PanasonicLightingOperation.values().mapIndexed { index, operation ->
            compatible(operation, 2, 38, "stored-$index").copy(name = "元のボタン $index")
        }
        val before = lighting(actions).copy(remoteModelId = null)
        val assigned = before.copy(remoteModelId = RemoteModel.PANASONIC_HK9488.id)
        val decoded = InfraredRemoteJson.decode(InfraredRemoteJson.encode(listOf(assigned))).single()
        assertEquals(assigned, decoded)
        assertEquals(before.actions, decoded.actions)
        assertEquals(before.actions.map { it.signal.toJson() }, decoded.actions.map { it.signal.toJson() })
        assertNull(before.remoteModelId)
    }

    @Test
    fun renamedControlsBindByVerifiedSignalAndReuseTheFirstDuplicateWithoutChangingStorage() {
        val original = PanasonicLightingOperation.values().map { compatible(it).copy(name = "変更済み ${it.name}") }
        val duplicate = compatible(PanasonicLightingOperation.BRIGHTER, id = "duplicate")
        val device = lighting(original + duplicate)
        val serialized = InfraredRemoteJson.encode(listOf(device))
        val bindings = panasonicLightingLayoutBindings(device)
        assertEquals(PanasonicLightingOperation.values().toSet(), bindings.keys)
        original.forEach { assertSame(it, bindings[it.operation()]) }
        assertSame(original.single { it.operation() == PanasonicLightingOperation.BRIGHTER },
            bindings[PanasonicLightingOperation.BRIGHTER])
        assertEquals(serialized, InfraredRemoteJson.encode(listOf(device)))
        assertTrue(device.actions.contains(duplicate))
    }

    @Test
    fun unassignedOrDifferentKindOfApplianceNeverAcquiresTheLightingBindings() {
        val action = compatible(PanasonicLightingOperation.FULL_ON)
        assertTrue(panasonicLightingLayoutBindings(lighting(listOf(action)).copy(remoteModelId = null)).isEmpty())
        assertTrue(panasonicLightingLayoutBindings(lighting(listOf(action)).copy(remoteModelId = "unknown-hk9488")).isEmpty())
        assertTrue(panasonicLightingLayoutBindings(lighting(listOf(action)).copy(category = "テレビ")).isEmpty())
    }

    @Test
    fun namesLearnedCopiesMalformedSignalsAndUnsupportedCarriersCannotCreateAButton() {
        val fullOn = compatible(PanasonicLightingOperation.FULL_ON)
        val learned = compatible(PanasonicLightingOperation.BRIGHTER).copy(signalSource = IrSignalSource.LEARNED)
        val namedWrong = compatible(PanasonicLightingOperation.NIGHT_LIGHT).copy(name = "明るい")
        val malformed = compatible(PanasonicLightingOperation.DIMMER).let { action ->
            action.copy(signal = action.signal.copy(data = action.signal.data.toMutableList().apply { this[2]++ }))
        }
        val otherSource = compatible(PanasonicLightingOperation.OFF).copy(signalSource = IrSignalSource.SONY_TV_COMPATIBLE)
        val unsupported = compatible(PanasonicLightingOperation.PREFERRED_ON).copy(transmitFrequencyKhz = 40)
        val bindings = panasonicLightingLayoutBindings(lighting(listOf(fullOn, learned, namedWrong, malformed,
            otherSource, unsupported)))
        assertEquals(setOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.NIGHT_LIGHT), bindings.keys)
        assertSame(namedWrong, bindings[PanasonicLightingOperation.NIGHT_LIGHT])
        assertNull(bindings[PanasonicLightingOperation.BRIGHTER])
        assertNull(bindings[PanasonicLightingOperation.DIMMER])
        assertNull(bindings[PanasonicLightingOperation.OFF])
        assertNull(bindings[PanasonicLightingOperation.PREFERRED_ON])
    }

    @Test
    fun preferredFullOnBindsOneChannelAndCarrierWithoutFillingGapsFromOthers() {
        val earlierOtherChannel = compatible(PanasonicLightingOperation.BRIGHTER, 1, 38, "earlier")
        val fullOn = compatible(PanasonicLightingOperation.FULL_ON, 2, 36, "chosen-full")
        val matching = compatible(PanasonicLightingOperation.PREFERRED_ON, 2, 36, "chosen-on")
        val wrongChannel = compatible(PanasonicLightingOperation.OFF, 3, 36, "other-channel")
        val wrongCarrier = compatible(PanasonicLightingOperation.NIGHT_LIGHT, 2, 38, "other-frequency")
        val overriddenMatching = compatible(PanasonicLightingOperation.DIMMER, 2, 38, "matching-override")
            .copy(transmitFrequencyKhz = 36)
        val bindings = panasonicLightingLayoutBindings(lighting(listOf(earlierOtherChannel, fullOn, matching,
            wrongChannel, wrongCarrier, overriddenMatching)))
        assertEquals(setOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.PREFERRED_ON,
            PanasonicLightingOperation.DIMMER), bindings.keys)
        assertSame(fullOn, bindings[PanasonicLightingOperation.FULL_ON])
        assertSame(matching, bindings[PanasonicLightingOperation.PREFERRED_ON])
        assertSame(overriddenMatching, bindings[PanasonicLightingOperation.DIMMER])
    }

    @Test
    fun partialHandsetUsesTheFirstVerifiedSettingAndLeavesAbsentControlsUnbound() {
        val brighter = compatible(PanasonicLightingOperation.BRIGHTER, 3, 38, "first")
        val dimmer = compatible(PanasonicLightingOperation.DIMMER, 3, 36, "effective-38")
            .copy(transmitFrequencyKhz = 38)
        val otherChannel = compatible(PanasonicLightingOperation.OFF, 1, 38, "other")
        val setup = compatible(PanasonicLightingOperation.CHANNEL_CONFIRM, 3, 38, "setup")
        val bindings = panasonicLightingLayoutBindings(lighting(listOf(brighter, dimmer, otherChannel, setup)))
        assertEquals(setOf(PanasonicLightingOperation.BRIGHTER, PanasonicLightingOperation.DIMMER,
            PanasonicLightingOperation.CHANNEL_CONFIRM), bindings.keys)
        assertSame(brighter, bindings[PanasonicLightingOperation.BRIGHTER])
        assertSame(dimmer, bindings[PanasonicLightingOperation.DIMMER])
        assertSame(setup, bindings[PanasonicLightingOperation.CHANNEL_CONFIRM])
        assertNull(bindings[PanasonicLightingOperation.FULL_ON])
        assertNull(bindings[PanasonicLightingOperation.OFF])
    }

    private fun lighting(actions: List<IrRemoteAction>) = IrRemoteDevice(
        "lighting", "照明", "照明", actions, RemoteModel.PANASONIC_HK9488.id)

    private fun compatible(operation: PanasonicLightingOperation, channel: Int = 1,
        frequency: Int = 38, id: String = operation.name) = IrRemoteAction(
        id, operation.label, panasonicLightingSignal(operation, channel, frequency),
        IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)

    private fun IrRemoteAction.operation() = identifyPanasonicLightingPreset(signal)!!.operation

    private fun positionedOperations(row: RemoteLayoutRow): List<PanasonicLightingOperation?> =
        row.keys.map { (it as? RemoteLayoutKey.Panasonic)?.operation }
}
