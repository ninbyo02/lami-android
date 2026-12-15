package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class RemoteControlApiTest {
    @Test
    fun catalogIsDynamicAndDoesNotGuessUnknownLearningFromButtonNames() {
        val f = Fixture()
        val first = f.api.catalog()
        assertTrue(first.ok)
        assertEquals("未来メーカー", first.devices.single().name)
        assertFalse(first.devices.single().supportsAcState)
        val unknown = first.devices.single().actions.single()
        assertEquals(RemoteControlSemanticKind.UNKNOWN, unknown.semantic.kind)
        assertTrue(unknown.canSend)
        assertFalse(unknown.supportsRepeat)
        assertEquals(remoteControlDeviceRevision(f.devices.single()), unknown.deviceRevision)
        f.devices = f.devices + f.device.copy(id = "second", name = "照明", actions = emptyList())
        assertEquals(listOf("device", "second"), f.api.catalog().devices.map { it.id })
        assertEquals(0, f.transmissions.size)
        assertEquals(0, f.saves)
    }

    @Test
    fun catalogDescribesVerifiedToggleRepeatAndConfigurationSemantics() {
        val f = Fixture()
        val sony = listOf(SonyTvOperation.POWER, SonyTvOperation.VOLUME_UP).map {
            IrRemoteAction(it.name, "任意の名前", sonyTvSignal(it), signalSource = IrSignalSource.SONY_TV_COMPATIBLE)
        }
        val lighting = listOf(PanasonicLightingOperation.SLEEP_30, PanasonicLightingOperation.BRIGHTER,
            PanasonicLightingOperation.CHANNEL_CONFIRM).map {
            IrRemoteAction(it.name, "任意の名前", panasonicLightingSignal(it, 2, 38),
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        }
        f.devices = listOf(IrRemoteDevice("tv", "TV", "テレビ", sony), IrRemoteDevice("light", "照明", "照明", lighting))
        val catalog = f.api.catalog().devices
        assertEquals(RemoteControlSemanticKind.TOGGLE, catalog[0].actions[0].semantic.kind)
        assertTrue(catalog[0].actions[1].supportsRepeat)
        assertEquals(RemoteControlSemanticKind.TOGGLE, catalog[1].actions[0].semantic.kind)
        assertTrue(catalog[1].actions[1].supportsRepeat)
        assertEquals(RemoteControlSemanticKind.CONFIGURATION, catalog[1].actions[2].semantic.kind)
        assertFalse(catalog[1].actions[2].canSend)
        assertNotNull(catalog[1].actions[2].reason)
        assertEquals(0, f.transmissions.size)
    }

    @Test
    fun learnedFixedStateDisplayAndTypedHalfDegreeLimitsAreExplicit() {
        val f = Fixture(ac = true)
        val generated = toshibaAcSignal(ToshibaAcState(power = true))
        f.devices = listOf(f.device.copy(actions = listOf(f.action.copy(name = "温度UP",
            signal = generated.copy(data = generated.data.dropLast(1))))))
        val device = f.api.catalog().devices.single()
        assertEquals("冷房26.0℃（学習）", device.actions.single().displayName)
        assertEquals(RemoteControlSemanticKind.FIXED_STATE, device.actions.single().semantic.kind)
        assertTrue(device.supportsAcState)
        assertEquals("set_ac_state", device.typedAcOperationId)
        val capabilities = device.typedAcCapabilities!!
        assertEquals(34, capabilities.minTemperatureHalfDegrees)
        assertEquals(60, capabilities.maxTemperatureHalfDegrees)
        assertEquals(1, capabilities.temperatureStepHalfDegrees)
        assertEquals(listOf(ToshibaAcMode.DRY, ToshibaAcMode.AUTO), capabilities.forcedAutoFanModes)
        assertTrue(capabilities.fanModeHasNoTemperature)
        assertTrue(capabilities.canSend)
        f.loadStateError = IOException("corrupt")
        val corrupt = f.api.catalog().devices.single()
        assertFalse(corrupt.typedAcCapabilities!!.canSend)
        assertFalse(corrupt.actions.single().canSend)
        assertNotNull(corrupt.typedAcCapabilities.reason)
    }

    @Test
    fun pressingUsesTheSavedSignalOnceAndCachesSuccessEvenIfTheDeviceLaterChanges() {
        val f = Fixture()
        val before = InfraredRemoteJson.encode(f.devices)
        val id = f.id()
        val revision = remoteControlDeviceRevision(f.device)
        val sent = f.api.press("device", "action", id, revision)
        assertTrue(sent.ok)
        assertTrue(sent.emitted)
        assertFalse(sent.applianceStateConfirmed)
        assertEquals(InfraredTransmitSource.PHONE, sent.transmitSource)
        assertEquals(listOf(f.action.signal), f.transmissions)
        assertEquals(before, InfraredRemoteJson.encode(f.devices))
        f.devices = emptyList()
        val duplicate = f.api.press("device", "action", id, revision)
        assertEquals(sent.copy(replayed = true), duplicate)
        assertEquals(1, f.transmissions.size)
        assertEquals(RemoteControlStatus.CONFLICT, f.api.press("device", "other", id, revision).status)
        assertEquals(1, f.transmissions.size)
    }

    @Test
    fun failedOrUncertainTransmissionIsNeverAutomaticallyRetried() {
        val f = Fixture(ac = true)
        val old = ToshibaAcState(true, ToshibaAcMode.HEAT, 22.5)
        f.base["device"] = ToshibaAcSavedState(old, old)
        f.transmitError = IOException("vendor transport failed after starting")
        val id = f.id()
        val result = f.api.setAcState("device", ToshibaAcState(true, temperatureC = 26.5), id)
        assertEquals(RemoteControlStatus.INDETERMINATE, result.status)
        assertTrue(result.emitted)
        assertFalse(result.applianceStateConfirmed)
        assertEquals(26.5, f.base["device"]!!.desired.temperatureC, 0.0)
        assertEquals(old, f.base["device"]!!.lastSent)
        f.transmitError = null
        assertEquals(result.copy(replayed = true), f.api.setAcState("device", ToshibaAcState(true, temperatureC = 26.5), id))
        assertEquals(1, f.transmissions.size)
    }

    @Test
    fun knownAcPresetsSynchronizeDesiredAndHistoryWhileOffRetainsDesiredSettings() {
        val f = Fixture(ac = true)
        val previous = ToshibaAcState(true, ToshibaAcMode.HEAT, 22.5, ToshibaAcFan.QUIET)
        f.base["device"] = ToshibaAcSavedState(previous, previous)
        f.devices = listOf(f.device.copy(actions = listOf(f.action.copy(signal = toshibaAcSignal(ToshibaAcState()),
            signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE))))
        val off = f.api.press("device", "action", f.id())
        assertTrue(off.ok)
        assertEquals(previous.copy(power = false), f.base["device"]!!.desired)
        assertEquals(previous.copy(power = false), f.base["device"]!!.lastSent)
        val desired = ToshibaAcState(true, ToshibaAcMode.COOL, 26.5, ToshibaAcFan.LOW)
        assertTrue(f.api.setAcState("device", desired, f.id()).ok)
        assertEquals(ToshibaAcSavedState(desired, desired), f.base["device"])
        assertEquals(toshibaAcSignal(desired), f.transmissions.last())
        assertEquals(2, f.transmissions.size)
    }

    @Test
    fun modeChangesUseTheLatestSavedTemperatureAndFanAndMemoizeOneSend() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(
            InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"),
        )
        val revision = f.api.catalog().devices.single().revision
        val latest = ToshibaAcState(false, ToshibaAcMode.COOL, 23.5, ToshibaAcFan.QUIET)
        f.base["device"] = ToshibaAcSavedState(latest)
        val id = f.id()
        val result = f.api.setAcMode("device", ToshibaAcMode.HEAT, id, revision)
        val heated = latest.copy(power = true, mode = ToshibaAcMode.HEAT)
        assertTrue(result.ok)
        assertEquals(heated, result.acState)
        assertEquals(InfraredTransmitSource.NATURE_REMO, result.transmitSource)
        assertEquals(listOf(toshibaAcSignal(heated)), f.transmissions)
        assertEquals(ToshibaAcSavedState(heated, heated), f.base["device"])
        assertEquals(result.copy(replayed = true), f.api.setAcMode("device", ToshibaAcMode.HEAT, id, revision))
        assertEquals(1, f.transmissions.size)

        val dry = f.api.setAcMode("device", ToshibaAcMode.DRY, f.id(), revision)
        assertEquals(heated.copy(mode = ToshibaAcMode.DRY, fan = ToshibaAcFan.AUTO), dry.acState)
        val fan = f.api.setAcMode("device", ToshibaAcMode.FAN, f.id(), revision)
        assertEquals(ToshibaAcState(true, ToshibaAcMode.FAN), fan.acState)
    }

    @Test
    fun modeChangeRejectsAnUnmatchedDeviceOrChangedDestinationBeforeSavingOrEmitting() {
        val unsupported = Fixture()
        val rejected = unsupported.api.setAcMode("device", ToshibaAcMode.HEAT, unsupported.id(),
            unsupported.api.catalog().devices.single().revision)
        assertEquals(RemoteControlStatus.REJECTED, rejected.status)
        assertEquals(0, unsupported.saves)
        assertTrue(unsupported.transmissions.isEmpty())

        val ac = Fixture(ac = true)
        val revision = ac.api.catalog().devices.single().revision
        ac.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        val changed = ac.api.setAcMode("device", ToshibaAcMode.HEAT, ac.id(), revision)
        assertEquals(RemoteControlStatus.CONFLICT, changed.status)
        assertFalse(changed.emitted)
        assertEquals(0, ac.saves)
        assertTrue(ac.transmissions.isEmpty())
    }

    @Test
    fun stopAcSendsTheCanonicalStopOnceAndPreservesSavedOperatingSettings() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(
            InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"),
        )
        val previous = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.5, ToshibaAcFan.QUIET)
        f.base["device"] = ToshibaAcSavedState(previous, previous)
        val revision = f.api.catalog().devices.single().revision
        val id = f.id()

        val result = f.api.stopAc("device", id, revision)
        val stopped = previous.copy(power = false)
        assertTrue(result.ok)
        assertTrue(result.emitted)
        assertFalse(result.applianceStateConfirmed)
        assertEquals(InfraredTransmitSource.NATURE_REMO, result.transmitSource)
        assertEquals(stopped, result.acState)
        assertEquals(ToshibaAcSavedState(stopped, stopped), f.base["device"])
        val canonicalStop = toshibaAcSignal(ToshibaAcState())
        assertEquals(listOf(canonicalStop), f.transmissions)
        assertEquals(result.copy(replayed = true), f.api.stopAc("device", id, revision))
        assertEquals(RemoteControlStatus.CONFLICT, f.api.setAcMode("device", ToshibaAcMode.HEAT, id, revision).status)
        assertEquals(listOf(canonicalStop), f.transmissions)
    }

    @Test
    fun stopAcRejectsChangedDestinationBeforeSavingOrEmitting() {
        val f = Fixture(ac = true)
        val revision = f.api.catalog().devices.single().revision
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        val result = f.api.stopAc("device", f.id(), revision)
        assertEquals(RemoteControlStatus.CONFLICT, result.status)
        assertFalse(result.emitted)
        assertEquals(0, f.saves)
        assertTrue(f.transmissions.isEmpty())
    }

    @Test
    fun linkedNatureStatesUseOneCloudPostAcrossTheChatNativeAndRegisteredButtonPaths() {
        val f = Fixture(ac = true)
        val running = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.0)
        val stopped = running.copy(power = false)
        val stop = IrRemoteAction("stop", "停止", toshibaAcSignal(stopped), IrPlaybackMode.ORIGINAL,
            signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE)
        val heat = stop.copy(id = "heat", name = "暖房", signal = toshibaAcSignal(running))
        f.devices = listOf(f.device.copy(actions = listOf(stop, heat)))
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        f.base["device"] = ToshibaAcSavedState(running, running)
        var cloudReads = 0
        val cloudWrites = mutableListOf<ToshibaAcState>()
        f.cloud = stateCloud("linked-v1") { state ->
            cloudReads++
            ({ cloudWrites.add(state); Unit })
        }
        val device = f.api.catalog().devices.single()
        assertEquals(0, cloudReads)
        assertTrue(device.actions.all { it.canSend })

        val request = f.id()
        val result = f.api.stopAc("device", request, device.revision)
        assertTrue(result.ok && result.emitted && result.remoCloudAccepted)
        assertFalse(result.applianceStateConfirmed)
        assertEquals(InfraredTransmitSource.NATURE_REMO, result.transmitSource)
        assertEquals(ToshibaAcSavedState(stopped, stopped), f.base["device"])
        assertEquals(result.copy(replayed = true), f.api.stopAc("device", request, device.revision))
        assertTrue(f.api.setAcState("device", stopped, f.id(), device.revision).remoCloudAccepted)
        assertTrue(f.api.press("device", stop.id, f.id(), device.revision).remoCloudAccepted)
        assertEquals(3, cloudReads)
        assertEquals(listOf(stopped, stopped, stopped), cloudWrites)
        assertTrue(f.transmissions.isEmpty())

        assertTrue(f.api.setAcMode("device", ToshibaAcMode.HEAT, f.id(), device.revision).remoCloudAccepted)
        assertTrue(f.api.press("device", heat.id, f.id(), device.revision).remoCloudAccepted)
        assertEquals(listOf(stopped, stopped, stopped, running, running), cloudWrites)
        assertTrue(f.transmissions.isEmpty())
        f.snapshot = InfraredTransmitSnapshot()
        assertTrue(f.api.stopAc("device", f.id(), f.api.catalog().devices.single().revision).ok)
        assertEquals(toshibaAcSignal(stopped), f.transmissions.last())
        assertEquals(5, cloudWrites.size)
    }

    @Test
    fun compatibleHalfDegreesRetainTheCloudStopAcrossAllStopEntryPoints() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        val running = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.0, ToshibaAcFan.QUIET)
        val stop = IrRemoteAction("stop", "停止", toshibaAcSignal(running.copy(power = false)), IrPlaybackMode.ORIGINAL,
            signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE)
        f.devices = listOf(f.device.copy(actions = listOf(stop)))
        f.base["device"] = ToshibaAcSavedState(running, running)
        val cloudWrites = mutableListOf<ToshibaAcState>()
        f.cloud = RemoteControlCloudAc("retained-link", prepareState = { state ->
            check(!state.power) { "Powered settings must use local half-degree IR" }
            ({ cloudWrites.add(state); Unit })
        }, prepareFixedButton = { error("Unexpected fixed button") }, compatibleStateIr = true)
        val device = f.api.catalog().devices.single()
        assertFalse(device.typedAcCapabilities!!.cloudLinked)
        assertEquals(1, device.typedAcCapabilities.temperatureStepHalfDegrees)
        val half = running.copy(temperatureC = 27.5)
        assertTrue(f.api.changeAcSettings("device", f.id(), device.revision, temperatureC = 27.5).ok)
        assertEquals(listOf(toshibaAcSignal(half)), f.transmissions)
        assertTrue(cloudWrites.isEmpty())
        val request = f.id()
        val stopped = half.copy(power = false)
        val result = f.api.stopAc("device", request, device.revision)
        assertTrue(result.ok && result.emitted && result.remoCloudAccepted)
        assertEquals(result.copy(replayed = true), f.api.stopAc("device", request, device.revision))
        assertTrue(f.api.setAcState("device", stopped, f.id(), device.revision).remoCloudAccepted)
        assertTrue(f.api.press("device", stop.id, f.id(), device.revision).remoCloudAccepted)
        assertEquals(listOf(stopped, stopped, stopped), cloudWrites)
        assertEquals(listOf(toshibaAcSignal(half)), f.transmissions)
        assertEquals(ToshibaAcSavedState(stopped, stopped), f.base["device"])
    }

    @Test
    fun wholeDegreePowerOnUsesTheRetainedPresetAndKeepsTheRevisionAndExactSavedState() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        val saved = ToshibaAcState(false, ToshibaAcMode.HEAT, 27.0, ToshibaAcFan.HIGH)
        f.base["device"] = ToshibaAcSavedState(saved, saved)
        val sent = mutableListOf<ToshibaAcState>()
        f.cloud = RemoteControlCloudAc("retained", prepareState = { state -> { sent.add(state); Unit } },
            prepareFixedButton = { error("No fixed button") }, compatibleStateIr = true)
        val revision = f.api.catalog().devices.single().revision
        val request = f.id()
        val result = f.api.changeAcSettings("device", request, revision, start = true)
        assertTrue(result.ok && result.emitted && result.remoCloudAccepted)
        assertNull(result.historyWarning)
        assertEquals(listOf(saved.copy(power = true)), sent)
        assertEquals(ToshibaAcSavedState(saved.copy(power = true), saved.copy(power = true)), f.base["device"])
        assertEquals(result.copy(replayed = true), f.api.changeAcSettings("device", request, revision, start = true))
        assertEquals(1, sent.size)
        // A later, explicit ON must still send when desired=ON but physical reception is unknown.
        assertTrue(f.api.changeAcSettings("device", f.id(), revision, start = true).remoCloudAccepted)
        assertEquals(2, sent.size)
        assertEquals(revision, f.api.catalog().devices.single().revision)
        assertTrue(f.transmissions.isEmpty())
    }

    @Test
    fun combinesSettingsInOnePresetSendAndRetainsFieldsOmittedFromLaterRequests() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        val stopped = ToshibaAcState(false, ToshibaAcMode.COOL, 26.0, ToshibaAcFan.MEDIUM)
        f.base["device"] = ToshibaAcSavedState(stopped, stopped)
        val sent = mutableListOf<ToshibaAcState>()
        f.cloud = stateCloud("retained", compatible = true) { state -> { sent += state } }
        val revision = f.api.catalog().devices.single().revision

        val heat = f.api.changeAcSettings("device", f.id(), revision, mode = ToshibaAcMode.HEAT, temperatureC = 27.0, start = true)
        val heated = stopped.copy(power = true, mode = ToshibaAcMode.HEAT, temperatureC = 27.0)
        assertTrue(heat.remoCloudAccepted)
        assertEquals(listOf(heated), sent)

        val request = f.id()
        fun change() = f.api.changeAcSettings("device", request, revision, temperatureC = 28.0, fan = ToshibaAcFan.LOW)
        val changed = heated.copy(temperatureC = 28.0, fan = ToshibaAcFan.LOW)
        val result = change()
        assertTrue(result.remoCloudAccepted)
        assertEquals(changed, result.acState)
        assertEquals(result.copy(replayed = true), change())
        assertEquals(listOf(heated, changed), sent)
        assertEquals(ToshibaAcSavedState(changed, changed), f.base["device"])
        assertTrue(f.transmissions.isEmpty())
    }

    @Test
    fun aHalfDegreeCombinedStartUsesCompatibleIrAndAnOffStateOnlySavesEdits() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        f.cloud = stateCloud("retained", compatible = true) { error("No preset preparation for these requests") }
        val revision = f.api.catalog().devices.single().revision

        val edit = f.api.changeAcSettings("device", f.id(), revision, temperatureC = 27.0, fan = ToshibaAcFan.QUIET)
        assertTrue(edit.ok)
        assertFalse(edit.emitted)
        assertEquals(ToshibaAcState(false, ToshibaAcMode.COOL, 27.0, ToshibaAcFan.QUIET), edit.acState)

        val start = f.api.changeAcSettings("device", f.id(), revision, mode = ToshibaAcMode.HEAT, temperatureC = 27.5, start = true)
        val expected = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.5, ToshibaAcFan.QUIET)
        assertTrue(start.ok && start.emitted)
        assertFalse(start.remoCloudAccepted)
        assertEquals(listOf(toshibaAcSignal(expected)), f.transmissions)
        assertEquals(expected, start.acState)
    }

    @Test
    fun canUseCompatibleIrWhenThePresetCannotPrepareTheCombinedSettings() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        var prepares = 0
        f.cloud = stateCloud("retained", compatible = true) {
            prepares++
            throw NatureCloudAcStopException("Preset does not offer the requested fan speed")
        }
        val revision = f.api.catalog().devices.single().revision
        val result = f.api.changeAcSettings("device", f.id(), revision, mode = ToshibaAcMode.HEAT,
            temperatureC = 27.0, fan = ToshibaAcFan.QUIET, start = true)
        val expected = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.0, ToshibaAcFan.QUIET)
        assertTrue(result.ok && result.emitted)
        assertFalse(result.remoCloudAccepted)
        assertEquals(expected, result.acState)
        assertEquals(1, prepares)
        assertEquals(listOf(toshibaAcSignal(expected)), f.transmissions)
    }

    @Test
    fun phoneAndUnlinkedPowerOnCannotChooseAnUnrequestedCloudDestination() {
        for (phone in listOf(false, true)) {
            val f = Fixture(ac = true)
            f.snapshot = if (phone) InfraredTransmitSnapshot() else
                InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
            val state = ToshibaAcState(false, ToshibaAcMode.HEAT, 27.0, ToshibaAcFan.HIGH)
            f.base["device"] = ToshibaAcSavedState(state, state)
            if (phone) f.cloud = RemoteControlCloudAc("unselected", prepareState = { error("Phone must not use cloud") },
                prepareFixedButton = { error("No fixed button") }, compatibleStateIr = true)
            val revision = f.api.catalog().devices.single().revision
            val result = f.api.changeAcSettings("device", f.id(), revision, start = true)
            assertTrue(result.ok && result.emitted)
            assertFalse(result.remoCloudAccepted)
            assertEquals(listOf(toshibaAcSignal(state.copy(power = true))), f.transmissions)
        }
    }

    @Test
    fun anUncertainCombinedPresetSendNeverFallsBackToRawOrRetriesTheRequest() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        val state = ToshibaAcState(false, ToshibaAcMode.HEAT, 27.0, ToshibaAcFan.HIGH)
        f.base["device"] = ToshibaAcSavedState(state, state)
        var sends = 0
        f.cloud = stateCloud("retained", compatible = true) {
            {
                sends++
                throw NatureCloudAcStopException("Unexpected preset response", 400)
            }
        }
        val revision = f.api.catalog().devices.single().revision
        val request = f.id()
        fun change() = f.api.changeAcSettings("device", request, revision, mode = ToshibaAcMode.HEAT,
            temperatureC = 28.0, fan = ToshibaAcFan.LOW, start = true)
        val result = change()
        assertEquals(RemoteControlStatus.INDETERMINATE, result.status)
        assertTrue(result.message.contains("Nature APIがHTTP 400を返しました。"))
        assertTrue(result.emitted)
        assertEquals(result.copy(replayed = true), change())
        assertEquals(1, sends)
        assertTrue(f.transmissions.isEmpty())
        assertEquals(state, f.base["device"]!!.lastSent)
    }

    @Test
    fun changingTheRetainedBindingWhilePreparingPowerOnPreventsAnySendOrSave() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        f.base["device"] = ToshibaAcSavedState(ToshibaAcState(false, ToshibaAcMode.HEAT, 27.0, ToshibaAcFan.HIGH))
        var sends = 0
        f.cloud = RemoteControlCloudAc("old", prepareState = {
            f.cloud = RemoteControlCloudAc("new", prepareState = { error("New binding cannot prepare") },
                prepareFixedButton = { error("No fixed button") }, compatibleStateIr = true)
            ({ sends++; Unit })
        }, prepareFixedButton = { error("No fixed button") }, compatibleStateIr = true)
        val revision = f.api.catalog().devices.single().revision
        val result = f.api.changeAcSettings("device", f.id(), revision, start = true)
        assertEquals(RemoteControlStatus.CONFLICT, result.status)
        assertFalse(result.emitted)
        assertEquals(0, sends)
        assertEquals(0, f.saves)
        assertTrue(f.transmissions.isEmpty())
    }

    @Test
    fun failedCloudStopInCompatibleModeNeverFallsBackToRawOrRetries() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        var attempts = 0
        f.cloud = RemoteControlCloudAc("retained-link", prepareState = {
            ({ attempts++; throw IOException("Uncertain cloud send") })
        }, prepareFixedButton = { error("Unexpected fixed button") }, compatibleStateIr = true)
        val revision = f.api.catalog().devices.single().revision
        val request = f.id()
        val result = f.api.stopAc("device", request, revision)
        assertEquals(RemoteControlStatus.INDETERMINATE, result.status)
        assertTrue(result.emitted)
        assertEquals(result.copy(replayed = true), f.api.stopAc("device", request, revision))
        assertEquals(1, attempts)
        assertTrue(f.transmissions.isEmpty())
    }

    @Test
    fun compatibleRouteChoiceAndRetainedStopLinkAreBothBoundToTheRevision() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        fun binding(revision: String, compatible: Boolean) = RemoteControlCloudAc(revision,
            prepareState = { error("Stale routes must not prepare a send") },
            prepareFixedButton = { error("Unexpected fixed button") }, compatibleStateIr = compatible)
        f.cloud = binding("link-one", true)
        val original = f.api.catalog().devices.single().revision
        f.cloud = binding("link-one", false)
        assertNotEquals(original, f.api.catalog().devices.single().revision)
        assertEquals(RemoteControlStatus.CONFLICT, f.api.stopAc("device", f.id(), original).status)
        f.cloud = binding("link-two", true)
        assertNotEquals(original, f.api.catalog().devices.single().revision)
        assertEquals(RemoteControlStatus.CONFLICT, f.api.stopAc("device", f.id(), original).status)
        assertEquals(RemoteControlStatus.CONFLICT,
            f.api.changeAcSettings("device", f.id(), original, temperatureC = 27.5).status)
        assertTrue(f.transmissions.isEmpty())
        assertEquals(0, f.saves)
    }

    @Test
    fun cloudWorksWithoutLanAndKeepsSettingsSeparateFromFixedButtons() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(source = InfraredTransmitSource.NATURE_REMO)
        val states = mutableListOf<ToshibaAcState>()
        val buttons = mutableListOf<NatureCloudAcFixedButton>()
        f.cloud = RemoteControlCloudAc(
            "linked",
            prepareState = { state -> { states.add(state) } },
            prepareFixedButton = { button -> { buttons.add(button) } },
        )
        val device = f.api.catalog().devices.single()
        val capabilities = requireNotNull(device.typedAcCapabilities)
        assertTrue(capabilities.cloudLinked && capabilities.canSend)
        assertEquals(32, capabilities.minTemperatureHalfDegrees)
        assertEquals(2, capabilities.temperatureStepHalfDegrees)
        val saved = f.api.changeAcSettings("device", f.id(), device.revision, temperatureC = 16.0)
        assertTrue(saved.ok)
        assertFalse(saved.emitted)
        assertTrue(states.isEmpty())
        val started = f.api.changeAcSettings("device", f.id(), device.revision, start = true, fan = ToshibaAcFan.HIGH)
        assertTrue(started.remoCloudAccepted)
        assertEquals(listOf(ToshibaAcState(true, ToshibaAcMode.COOL, 16.0, ToshibaAcFan.HIGH)), states)
        val request = f.id()
        val swing = f.api.sendAcFixedButton("device", NatureCloudAcFixedButton.SWING, request, device.revision)
        assertTrue(swing.remoCloudAccepted)
        assertTrue(f.api.sendAcFixedButton("device", NatureCloudAcFixedButton.SWING, request, device.revision).replayed)
        assertTrue(f.api.sendAcFixedButton("device", NatureCloudAcFixedButton.TILT, f.id(), device.revision).remoCloudAccepted)
        assertEquals(listOf(NatureCloudAcFixedButton.SWING, NatureCloudAcFixedButton.TILT), buttons)
        assertEquals(ToshibaAcSavedState(states.single(), states.single()), f.base["device"])
        assertTrue(f.transmissions.isEmpty())
    }

    @Test
    fun localAcHalfDegreesKeepFractionsAndNeverReplayACompletedRequest() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, "http://127.0.0.1:12345/messages")
        val previous = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.0, ToshibaAcFan.QUIET)
        f.base["device"] = ToshibaAcSavedState(previous, previous)
        val revision = f.api.catalog().devices.single().revision
        val request = f.id()
        val result = f.api.changeAcSettings("device", request, revision, temperatureStepHalfDegrees = 1)
        val half = previous.copy(temperatureC = 27.5)
        assertTrue(result.ok); assertTrue(result.emitted); assertFalse(result.remoCloudAccepted)
        assertEquals(half, result.acState)
        assertEquals(listOf(toshibaAcSignal(half)), f.transmissions)
        assertTrue(f.api.changeAcSettings("device", request, revision, temperatureStepHalfDegrees = 1).replayed)
        assertEquals(1, f.transmissions.size)
        val next = f.api.changeAcSettings("device", f.id(), revision, temperatureStepHalfDegrees = 2)
        assertEquals(28.5, next.acState?.temperatureC)
        assertEquals(toshibaAcSignal(half.copy(temperatureC = 28.5)), f.transmissions.last())
    }

    @Test
    fun localAcOffEditsAndHalfDegreeBoundsCannotEmitOrRound() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, "http://127.0.0.1:12345/messages")
        val stopped = ToshibaAcState(false, ToshibaAcMode.COOL, 26.0)
        f.base["device"] = ToshibaAcSavedState(stopped, stopped)
        val revision = f.api.catalog().devices.single().revision
        val saved = f.api.changeAcSettings("device", f.id(), revision, temperatureStepHalfDegrees = 1)
        assertTrue(saved.ok); assertFalse(saved.emitted)
        assertEquals(26.5, f.base["device"]?.desired?.temperatureC)
        for ((initial, step) in listOf(17.0 to -1, 30.0 to 1)) {
            val running = stopped.copy(power = true, temperatureC = initial)
            f.base["device"] = ToshibaAcSavedState(running, running)
            val rejected = f.api.changeAcSettings("device", f.id(), revision, temperatureStepHalfDegrees = step)
            assertEquals(RemoteControlStatus.INVALID_REQUEST, rejected.status)
            assertEquals(running, f.base["device"]?.desired)
        }
        assertTrue(f.transmissions.isEmpty())
    }

    @Test
    fun localVaneChangesKeepTheHalfDegreeTemperatureAndTimerSelection() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, "http://127.0.0.1:12345/messages")
        val running = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.5, ToshibaAcFan.QUIET)
        f.base["device"] = ToshibaAcSavedState(running, running)
        val auxiliary = ToshibaAcAuxSavedState(timerSelection = ToshibaAcTimerSelection(onMinutes = 90))
        f.aux["device"] = auxiliary
        val revision = f.api.catalog().devices.single().revision
        val request = f.id()
        val result = f.api.sendAcFixedButton("device", NatureCloudAcFixedButton.TILT, request, revision)
        assertTrue(result.ok); assertFalse(result.remoCloudAccepted)
        assertEquals(listOf(toshibaAcDirectionSignal(ToshibaAcDirection.TOP)), f.transmissions)
        assertEquals(ToshibaAcSavedState(running, running), f.base["device"])
        assertEquals(auxiliary.timerSelection, f.aux["device"]?.timerSelection)
        assertTrue(f.api.sendAcFixedButton("device", NatureCloudAcFixedButton.TILT, request, revision).replayed)
        assertEquals(1, f.transmissions.size)
    }

    @Test
    fun localSwingRequiresTheExplicitLearnedBindingAndLeavesTheHalfDegreeStateUnchanged() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, "http://127.0.0.1:12345/messages")
        val running = ToshibaAcState(true, ToshibaAcMode.COOL, 26.5)
        f.base["device"] = ToshibaAcSavedState(running, running)
        var revision = f.api.catalog().devices.single().revision
        val missing = f.api.sendAcFixedButton("device", NatureCloudAcFixedButton.SWING, f.id(), revision)
        assertFalse(missing.emitted)
        assertTrue(f.transmissions.isEmpty())
        val waveform = RemoSignal("us", 38, listOf(592, 592, 592, 5485))
        val learned = IrRemoteAction("bound-swing", "スイング", waveform, IrPlaybackMode.ORIGINAL,
            signalSource = IrSignalSource.LEARNED)
        f.devices = f.devices.map { it.copy(actions = it.actions + learned, acSwingActionId = learned.id) }
        revision = f.api.catalog().devices.single().revision
        val sent = f.api.sendAcFixedButton("device", NatureCloudAcFixedButton.SWING, f.id(), revision)
        assertTrue(sent.ok)
        assertEquals(listOf(waveform), f.transmissions)
        assertEquals(ToshibaAcSavedState(running, running), f.base["device"])
    }

    @Test
    fun relativeAcSettingsUseLatestSavedLevelsAndSendTheMergedSettingOnce() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(source = InfraredTransmitSource.NATURE_REMO)
        val states = mutableListOf<ToshibaAcState>()
        f.cloud = stateCloud("linked") { state -> { states.add(state) } }
        val revision = f.api.catalog().devices.single().revision
        val previous = ToshibaAcState(true, ToshibaAcMode.HEAT, 26.5, ToshibaAcFan.LOW)
        f.base["device"] = ToshibaAcSavedState(previous, previous)

        val request = f.id()
        val warmer = f.api.changeAcSettings("device", request, revision, temperatureStepHalfDegrees = 4, fanStep = 2)
        val expectedWarmer = previous.copy(temperatureC = 28.0, fan = ToshibaAcFan.HIGH)
        assertTrue(warmer.remoCloudAccepted)
        assertEquals(expectedWarmer, warmer.acState)
        assertEquals(warmer.copy(replayed = true),
            f.api.changeAcSettings("device", request, revision, temperatureStepHalfDegrees = 4, fanStep = 2))
        assertEquals(RemoteControlStatus.CONFLICT,
            f.api.changeAcSettings("device", request, revision, temperatureStepHalfDegrees = 4, fanStep = 1).status)

        val cooler = f.api.changeAcSettings("device", f.id(), revision, temperatureStepHalfDegrees = -6, fanStep = -3)
        val expectedCooler = expectedWarmer.copy(temperatureC = 25.0, fan = ToshibaAcFan.QUIET)
        assertTrue(cooler.remoCloudAccepted)
        assertEquals(listOf(expectedWarmer, expectedCooler), states)
        assertEquals(ToshibaAcSavedState(expectedCooler, expectedCooler), f.base["device"])
        assertTrue(f.transmissions.isEmpty())
    }

    @Test
    fun relativeAcSettingsRejectAutoOrOutOfRangeBeforeSavingOrPreparingASend() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(source = InfraredTransmitSource.NATURE_REMO)
        var prepares = 0
        f.cloud = stateCloud("linked") {
            prepares++
            {}
        }
        val revision = f.api.catalog().devices.single().revision
        val automaticFan = ToshibaAcState(true, ToshibaAcMode.HEAT, 30.0, ToshibaAcFan.AUTO)
        f.base["device"] = ToshibaAcSavedState(automaticFan, automaticFan)
        val autoFan = f.api.changeAcSettings("device", f.id(), revision, fanStep = 1)
        assertTrue(autoFan.message.contains("風量を1〜5段階のいずれかで指定"))
        val hot = f.api.changeAcSettings("device", f.id(), revision, temperatureStepHalfDegrees = 2)
        val dry = f.api.changeAcSettings("device", f.id(), revision, mode = ToshibaAcMode.DRY, fanStep = 1)
        assertTrue(dry.message.contains("除湿・自動運転"))

        val maximumFan = automaticFan.copy(fan = ToshibaAcFan.POWERFUL)
        f.base["device"] = ToshibaAcSavedState(maximumFan, maximumFan)
        val tooMuch = f.api.changeAcSettings("device", f.id(), revision, fanStep = 1)
        val conflictingFan = f.api.changeAcSettings("device", f.id(), revision, fan = ToshibaAcFan.HIGH, fanStep = -1)
        for (result in listOf(autoFan, hot, dry, tooMuch, conflictingFan)) {
            assertEquals(RemoteControlStatus.INVALID_REQUEST, result.status)
            assertFalse(result.emitted)
        }
        assertEquals(ToshibaAcSavedState(maximumFan, maximumFan), f.base["device"])
        assertEquals(0, f.saves)
        assertEquals(0, prepares)
        assertTrue(f.transmissions.isEmpty())
    }

    @Test
    fun relativeAcSettingsWhileStoppedSaveTheNextSettingWithoutPreparingASend() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(source = InfraredTransmitSource.NATURE_REMO)
        f.cloud = stateCloud("linked") { error("Do not prepare a send while stopped") }
        val stopped = ToshibaAcState(false, ToshibaAcMode.COOL, 27.5, ToshibaAcFan.HIGH)
        f.base["device"] = ToshibaAcSavedState(stopped, stopped)
        val revision = f.api.catalog().devices.single().revision

        val result = f.api.changeAcSettings("device", f.id(), revision, temperatureStepHalfDegrees = -4, fanStep = -2)
        val expected = stopped.copy(temperatureC = 26.0, fan = ToshibaAcFan.LOW)
        assertTrue(result.ok)
        assertFalse(result.emitted)
        assertEquals(ToshibaAcSavedState(expected, stopped), f.base["device"])
        assertTrue(f.transmissions.isEmpty())
    }

    @Test
    fun relativeTemperatureChecksTheModeAndPreservesThePowerAndFan() {
        val f = Fixture(ac = true)
        val heating = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.5, ToshibaAcFan.LOW)
        f.base["device"] = ToshibaAcSavedState(heating, heating)
        val revision = f.api.catalog().devices.single().revision

        val mismatch = f.api.changeAcSettings("device", f.id(), revision, temperatureStepHalfDegrees = 2,
            expectedMode = ToshibaAcMode.COOL)
        assertEquals(RemoteControlStatus.CONFLICT, mismatch.status)
        assertFalse(mismatch.emitted)
        assertEquals(ToshibaAcSavedState(heating, heating), f.base["device"])
        assertTrue(f.transmissions.isEmpty())

        val id = f.id()
        val updated = heating.copy(temperatureC = 28.5)
        val change = f.api.changeAcSettings("device", id, revision, temperatureStepHalfDegrees = 2,
            expectedMode = ToshibaAcMode.HEAT)
        assertTrue(change.ok && change.emitted)
        assertEquals(updated, change.acState)
        assertTrue(f.api.changeAcSettings("device", id, revision, temperatureStepHalfDegrees = 2,
            expectedMode = ToshibaAcMode.HEAT).replayed)
        assertEquals(listOf(toshibaAcSignal(updated)), f.transmissions)

        val stopped = updated.copy(power = false)
        f.base["device"] = ToshibaAcSavedState(stopped, stopped)
        val saved = f.api.changeAcSettings("device", f.id(), revision, temperatureStepHalfDegrees = 2,
            expectedMode = ToshibaAcMode.HEAT)
        assertTrue(saved.ok)
        assertFalse(saved.emitted)
        assertEquals(ToshibaAcSavedState(stopped.copy(temperatureC = 29.5), stopped), f.base["device"])
        assertEquals(1, f.transmissions.size)
    }

    @Test
    fun natureStopRejectsBindingChangesBeforePostAndNeverFallsBackAfterFailure() {
        val f = Fixture(ac = true)
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"))
        var emitted = 0
        f.cloud = stateCloud("old") {
            f.cloud = stateCloud("new") { error("Unexpected preparation") }
            ({ emitted++; Unit })
        }
        val stale = f.api.stopAc("device", f.id(), f.api.catalog().devices.single().revision)
        assertEquals(RemoteControlStatus.CONFLICT, stale.status)
        assertFalse(stale.emitted)
        assertEquals(0, f.saves)
        assertEquals(0, emitted)

        f.cloud = stateCloud("invalid") {
            throw NatureCloudAcStopException("Nature Cloudの認証を確認してください。", 401)
        }
        val rejected = f.api.stopAc("device", f.id(), f.api.catalog().devices.single().revision)
        assertEquals(RemoteControlStatus.REJECTED, rejected.status)
        assertFalse(rejected.emitted)
        assertEquals(0, f.saves)

        f.cloud = stateCloud("accepted-target") {
            {
                emitted++
                throw NatureCloudAcStopException("unconfirmed", 503)
            }
        }
        val revision = f.api.catalog().devices.single().revision
        val id = f.id()
        val uncertain = f.api.stopAc("device", id, revision)
        assertEquals(RemoteControlStatus.INDETERMINATE, uncertain.status)
        assertTrue(uncertain.emitted)
        assertFalse(uncertain.remoCloudAccepted)
        assertTrue(uncertain.message.contains("HTTP 503"))
        assertEquals(uncertain.copy(replayed = true), f.api.stopAc("device", id, revision))
        assertEquals(1, emitted)
        assertTrue(f.transmissions.isEmpty())
    }

    @Test
    fun unknownAcLearningInvalidatesRestartStateBeforeSendingAndPreservesAuxiliaryRecords() {
        val f = Fixture(ac = true)
        val previous = ToshibaAcState(true, ToshibaAcMode.HEAT, 23.5)
        val auxiliary = ToshibaAcAuxSavedState(ToshibaAcTimerSelection(onMinutes = 60), ToshibaAcDirection.HIGH, "previous")
        f.base["device"] = ToshibaAcSavedState(previous, previous)
        f.aux["device"] = auxiliary
        f.onTransmit = {
            assertEquals(previous.copy(power = false), f.base["device"]!!.desired)
            assertNull(f.base["device"]!!.lastSent)
        }
        val result = f.api.press("device", "action", f.id())
        assertTrue(result.ok)
        assertNotNull(result.stateWarning)
        assertEquals(auxiliary, f.aux["device"])
        assertEquals(0, f.auxSaves)
    }

    @Test
    fun suspectAcLearningAndChannelConfigurationAreRejectedWithoutSavingOrSending() {
        val f = Fixture(ac = true)
        f.devices = listOf(f.device.copy(acSwingActionId = "action", actions = listOf(
            f.action.copy(signal = RemoSignal("us", 38, listOf(65535, 500, 500))))))
        assertEquals(RemoteControlStatus.REJECTED, f.api.press("device", "action", f.id()).status)
        // A learned source tag cannot disguise the exact configuration waveform.
        f.devices = listOf(f.device.copy(actions = listOf(f.action.copy(signal = panasonicLightingSignal(
            PanasonicLightingOperation.CHANNEL_CONFIRM, 1, 38)))))
        assertEquals(RemoteControlStatus.REJECTED, f.api.press("device", "action", f.id()).status)
        assertEquals(0, f.saves)
        assertEquals(0, f.transmissions.size)
    }

    @Test
    fun dedicatedLightingSetupPressSendsOnlyTheSelectedRegisteredChannelOnceToRemo() {
        val f = Fixture()
        val setup = panasonicLightingSignal(PanasonicLightingOperation.CHANNEL_CONFIRM, 1, 38)
        f.devices = listOf(IrRemoteDevice("light", "照明", "照明", listOf(
            IrRemoteAction("setup", "チャンネル確定", setup, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE),
            IrRemoteAction("light-on", "点灯", panasonicLightingSignal(PanasonicLightingOperation.PREFERRED_ON, 1, 38)),
        ), RemoteModel.PANASONIC_HK9488.id))
        f.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, "http://192.0.2.1/messages")
        assertFalse(f.api.catalog().devices.single().actions.first().canSend)
        val catalog = f.api.catalogLightingChannelConfiguration(f.snapshot, 1).devices.single()
        assertEquals(listOf("setup"), catalog.actions.filter { it.canSend }.map { it.id })
        assertEquals(RemoteControlStatus.REJECTED, f.api.press("light", "setup", f.id(), catalog.revision).status)
        assertEquals(RemoteControlStatus.REJECTED, f.api.pressLightingChannelConfiguration(
            "light", "setup", f.id(), catalog.revision, 2,
        ).status)
        assertEquals(RemoteControlStatus.REJECTED, f.api.pressLightingChannelConfiguration(
            "light", "light-on", f.id(), catalog.revision, 1,
        ).status)
        assertEquals(RemoteControlStatus.CONFLICT, f.api.pressLightingChannelConfiguration(
            "light", "setup", f.id(), "old-revision", 1,
        ).status)
        val request = f.id()
        assertTrue(f.api.pressLightingChannelConfiguration("light", "setup", request, catalog.revision, 1).ok)
        assertTrue(f.api.pressLightingChannelConfiguration("light", "setup", request, catalog.revision, 1).replayed)
        assertEquals(listOf(setup), f.transmissions)
    }

    @Test
    fun typedStateRequiresTheExactModelAndCategoryButOtherSavedButtonsStillWork() {
        val f = Fixture()
        assertEquals(RemoteControlStatus.REJECTED, f.api.setAcState("device", ToshibaAcState(true), f.id()).status)
        f.devices = listOf(f.device.copy(category = "テレビ", remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id))
        assertEquals(RemoteControlStatus.REJECTED, f.api.setAcState("device", ToshibaAcState(true), f.id()).status)
        assertTrue(f.api.press("device", "action", f.id()).ok)
        assertEquals(1, f.transmissions.size)
    }

    @Test
    fun typedStateRejectsNoncanonicalExplicitSettingsRatherThanSilentlyReplacingThem() {
        val f = Fixture(ac = true)
        listOf(
            ToshibaAcState(true, ToshibaAcMode.DRY, 26.0, ToshibaAcFan.HIGH),
            ToshibaAcState(true, ToshibaAcMode.AUTO, 26.0, ToshibaAcFan.QUIET),
            ToshibaAcState(true, ToshibaAcMode.FAN, 25.5, ToshibaAcFan.AUTO),
            ToshibaAcState(false, ToshibaAcMode.FAN, 17.0, ToshibaAcFan.LOW),
        ).forEach { requested ->
            val result = f.api.setAcState("device", requested, f.id())
            assertEquals(RemoteControlStatus.INVALID_REQUEST, result.status)
            assertFalse(result.emitted)
        }
        assertEquals(0, f.saves)
        assertEquals(0, f.auxSaves)
        assertEquals(0, f.transmissions.size)
        assertTrue(f.base.isEmpty())
    }

    @Test
    fun stateSaveFailuresBlockEmissionAndHistoryFailuresRemainVisibleWithoutRetry() {
        val f = Fixture(ac = true)
        f.failSaveAt = 1
        assertEquals(RemoteControlStatus.STORAGE_ERROR, f.api.setAcState("device", ToshibaAcState(true), f.id()).status)
        assertEquals(0, f.transmissions.size)
        f.failSaveAt = 3 // Next operation saves desired, then fails its post-send history save.
        val id = f.id()
        val result = f.api.setAcState("device", ToshibaAcState(true, temperatureC = 26.5), id)
        assertTrue(result.ok)
        assertTrue(result.emitted)
        assertNotNull(result.historyWarning)
        assertNull(f.base["device"]!!.lastSent)
        assertTrue(f.api.setAcState("device", ToshibaAcState(true, temperatureC = 26.5), id).replayed)
        assertEquals(1, f.transmissions.size)
    }

    @Test
    fun oldCatalogRevisionAndALaterChangedTargetAreBothRejected() {
        val f = Fixture()
        val oldRevision = f.api.catalog().devices.single().revision
        f.devices = listOf(f.device.copy(name = "changed"))
        assertEquals(RemoteControlStatus.CONFLICT, f.api.press("device", "action", f.id(), oldRevision).status)
        f.loads = 0
        f.onLoad = { if (it == 2) f.devices = listOf(f.device.copy(actions = emptyList())) }
        assertEquals(RemoteControlStatus.CONFLICT, f.api.press("device", "action", f.id()).status)
        assertEquals(0, f.transmissions.size)
    }

    @Test
    fun cancellationAfterDesiredSaveAndCapabilityChangesPreventTransmission() {
        val f = Fixture(ac = true)
        f.validity = { it < 3 }
        assertEquals(RemoteControlStatus.REJECTED, f.api.setAcState("device", ToshibaAcState(true), f.id()).status)
        assertEquals(0, f.transmissions.size)
        assertNull(f.base["device"]!!.lastSent)
        f.validity = { true }
        f.onCapabilities = { if (it % 2 == 0) PhoneIrCapabilities(false, emptyList()) else f.capabilities }
        assertEquals(RemoteControlStatus.CONFLICT, f.api.press("device", "action", f.id()).status)
        assertEquals(0, f.transmissions.size)
    }

    @Test
    fun reservationsAndInFlightRequestsExcludeOtherWritesAndCannotBeReleasedByAnotherOwner() {
        val f = Fixture()
        val owner = Any()
        assertTrue(f.coordinator.tryBeginExclusiveSession(owner))
        val blockedId = f.id()
        assertEquals(RemoteControlStatus.BUSY, f.api.press("device", "action", blockedId).status)
        f.coordinator.endExclusiveSession(Any())
        assertFalse(f.coordinator.tryBeginExclusiveSession(Any()))
        f.coordinator.endExclusiveSession(owner)
        assertTrue(f.api.press("device", "action", blockedId).replayed)
        val id = f.id()
        f.onTransmit = {
            assertFalse(f.coordinator.tryBeginExclusiveSession(Any()))
            val inFlight = f.api.press("device", "action", id)
            assertEquals(RemoteControlStatus.INDETERMINATE, inFlight.status)
            assertTrue(inFlight.replayed)
            assertTrue(inFlight.emitted)
            assertEquals(RemoteControlStatus.BUSY, f.api.press("device", "action", f.id()).status)
        }
        assertTrue(f.api.press("device", "action", id).ok)
        assertEquals(1, f.transmissions.size)
        assertTrue(f.coordinator.tryBeginExclusiveSession(owner))
        f.coordinator.endExclusiveSession(owner)
    }

    @Test
    fun expiryAndForeignProcessTokensAreRejectedEvenAfterMemoCleanup() {
        val f = Fixture()
        val id = f.id()
        assertTrue(f.api.press("device", "action", id).ok)
        f.now += 15 * 60 * 1000L + 1
        assertTrue(f.api.press("device", "action", f.id()).ok) // Cleans expired records.
        assertEquals(RemoteControlStatus.REJECTED, f.api.press("device", "action", id).status)
        assertEquals(RemoteControlStatus.REJECTED, f.api.press("device", "action", newRemoteControlRequestId(f.now + 1)).status)
        val foreign = f.id().split(':').toMutableList().also { it[1] = "00000000-0000-0000-0000-000000000000" }.joinToString(":")
        assertEquals(RemoteControlStatus.INVALID_REQUEST, f.api.press("device", "action", foreign).status)
        assertEquals(RemoteControlStatus.INVALID_REQUEST, f.api.press("device", "action", "unbound-uuid").status)
        assertEquals(2, f.transmissions.size)
    }

    @Test
    fun boundedMemoOnlyFreesExpiredTokensWithoutMakingOldRequestsExecutableAgain() {
        var now = 2_000_000L
        val coordinator = RemoteControlCoordinator { now }
        val first = newRemoteControlRequestId(now)
        assertNotNull(coordinator.claim(first, "first").record)
        repeat(4095) { assertNotNull(coordinator.claim(newRemoteControlRequestId(now), "request-$it").record) }
        assertEquals(RemoteControlStatus.REJECTED,
            coordinator.claim(newRemoteControlRequestId(now), "over-limit").result!!.status)
        now += 15 * 60 * 1000L + 1
        assertNotNull(coordinator.claim(newRemoteControlRequestId(now), "new-window").record)
        assertEquals(RemoteControlStatus.REJECTED, coordinator.claim(first, "first").result!!.status)
    }

    @Test
    fun expiryDuringPortProcessingIsCheckedAgainImmediatelyBeforeEmission() {
        val f = Fixture(ac = true)
        val previous = ToshibaAcState(true, ToshibaAcMode.HEAT, 22.5)
        f.base["device"] = ToshibaAcSavedState(previous, previous)
        val id = f.id()
        f.onCapabilities = { call ->
            if (call == 2) f.now += 15 * 60 * 1000L + 1
            f.capabilities
        }
        val requested = ToshibaAcState(true, temperatureC = 26.5)
        val result = f.api.setAcState("device", requested, id)
        assertEquals(RemoteControlStatus.REJECTED, result.status)
        assertFalse(result.emitted)
        assertEquals(0, f.transmissions.size)
        // The already saved desired edit is retained, but no transmission history is invented.
        assertEquals(requested, f.base["device"]!!.desired)
        assertEquals(previous, f.base["device"]!!.lastSent)
        assertEquals(RemoteControlStatus.REJECTED, f.api.setAcState("device", requested, id).status)
        assertEquals(0, f.transmissions.size)
    }

    @Test
    fun unrelatedDeviceRemovalAfterEmissionDoesNotOverwriteHistoryOrPretendNoEmissionOccurred() {
        val f = Fixture(ac = true)
        f.onTransmit = { f.devices = emptyList() }
        val result = f.api.setAcState("device", ToshibaAcState(true, temperatureC = 26.5), f.id())
        assertTrue(result.ok)
        assertTrue(result.emitted)
        assertNotNull(result.historyWarning)
        assertNull(f.base["device"]!!.lastSent)
        assertFalse(result.applianceStateConfirmed)
    }

    private class Fixture(ac: Boolean = false) {
        var now = 1_000_000L
        val coordinator = RemoteControlCoordinator { now }
        val action = IrRemoteAction("action", "電源", RemoSignal("us", 38, listOf(900, 450, 600)))
        val device = IrRemoteDevice("device", "未来メーカー", if (ac) "エアコン" else "その他", listOf(action),
            remoteModelId = if (ac) RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id else "unknown-future-model")
        var devices = listOf(device)
        var snapshot = InfraredTransmitSnapshot()
        var capabilities = PhoneIrCapabilities(true, listOf(30_000..80_000))
        val base = mutableMapOf<String, ToshibaAcSavedState>()
        val aux = mutableMapOf<String, ToshibaAcAuxSavedState>()
        val transmissions = mutableListOf<RemoSignal>()
        var saves = 0
        var auxSaves = 0
        var loads = 0
        var validityCalls = 0
        var capabilityCalls = 0
        var failSaveAt: Int? = null
        var loadStateError: Exception? = null
        var transmitError: Exception? = null
        var onLoad: ((Int) -> Unit)? = null
        var validity: (Int) -> Boolean = { true }
        var onCapabilities: ((Int) -> PhoneIrCapabilities)? = null
        var onTransmit: (() -> Unit)? = null
        var cloud: RemoteControlCloudAc? = null
        val api = RemoteControlApi(RemoteControlPorts(
            loadDevices = { loads++; onLoad?.invoke(loads); devices },
            capabilities = { capabilityCalls++; onCapabilities?.invoke(capabilityCalls) ?: capabilities },
            transmit = ::emit,
            loadAcState = { id -> loadStateError?.let { throw it }; base[id] ?: ToshibaAcSavedState(ToshibaAcState()) },
            saveAcState = { id, state -> saves++; if (saves == failSaveAt) throw IOException("save failed"); base[id] = state },
            loadAcAuxState = { id -> aux[id] ?: ToshibaAcAuxSavedState() },
            saveAcAuxState = { id, state -> auxSaves++; aux[id] = state },
            isRequestValid = { validityCalls++; validity(validityCalls) },
            transmitSnapshot = { snapshot },
            transmitRouted = { _, signal -> emit(signal) },
            cloudAc = { id -> if (id == "device") cloud else null },
        ), coordinator)
        private fun emit(signal: RemoSignal) {
            transmissions.add(signal)
            onTransmit?.invoke()
            transmitError?.let { throw it }
        }
        fun id(): String = newRemoteControlRequestId(now)
    }

    private fun stateCloud(revision: String, compatible: Boolean = false, prepare: (ToshibaAcState) -> (() -> Unit)): RemoteControlCloudAc =
        RemoteControlCloudAc(revision, prepare, prepareFixedButton = { error("Unexpected fixed button") }, compatibleStateIr = compatible)
}
