package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoErrorKind
import io.github.ninbyo02.remotest.RemoException
import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class InfraredTransmitRouterTest {
    private val noIr = PhoneIrCapabilities(false, emptyList())
    private val remo = InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, "192.168.1.5")
    private val action = IrRemoteAction("action", "保存操作", RemoSignal("us", 35, listOf(800, 400, 600)), IrPlaybackMode.ORIGINAL)

    @Test fun remoOutputIgnoresPhoneEmitterAndDiscreteCarriersButPreservesSignalAndExplicitCarrier() {
        val f = Fixture()
        val before = action.signal.copy(data = action.signal.data.toList())
        val snapshot = f.router.snapshot()
        val capabilities = f.router.capabilities(snapshot)
        assertTrue(capabilities.hasEmitter)
        assertEquals(listOf(30_000..80_000), capabilities.carrierRangesHz)
        val prepared = f.router.prepare(action, snapshot)
        assertEquals(action.signal, prepared)
        f.router.send(prepared, snapshot)
        assertEquals(listOf("http://192.168.1.5/messages" to action.signal), f.remoCalls)
        assertEquals(0, f.phoneCalls.size)
        assertEquals(before, action.signal)
        assertEquals(36, f.router.prepare(action.copy(transmitFrequencyKhz = 36), snapshot).freq)
        f.settings = InfraredTransmitSettings()
        assertThrows(PhoneIrException::class.java) { f.router.prepare(action, f.router.snapshot()) }
    }

    @Test fun knownSonyNominalCarrierAndShortPressMatchTheExistingPhonePlaybackRules() {
        val f = Fixture()
        val original = sonyTvSignal(SonyTvOperation.VOLUME_UP).copy(freq = 39)
        val sony = action.copy(signal = original, playbackMode = IrPlaybackMode.SHORT_PRESS)
        assertEquals(phonePlaybackSignal(sony, PhoneIrCapabilities(true, listOf(30_000..80_000))),
            f.router.prepare(sony, f.router.snapshot()))
        assertEquals(40, f.router.prepare(sony, f.router.snapshot()).freq)
        assertEquals(39, original.freq)
        assertEquals(38, f.router.prepare(sony.copy(transmitFrequencyKhz = 38), f.router.snapshot()).freq)
    }

    @Test fun unconfiguredOrCorruptSettingsAndChangedDestinationsCannotFallBackToPhone() {
        val f = Fixture()
        val expected = f.router.snapshot()
        f.settings = remo.copy(remoHost = "192.168.1.6")
        assertThrows(IOException::class.java) { f.router.send(action.signal, expected) }
        f.settings = remo.copy(remoHost = "")
        assertThrows(PhoneIrException::class.java) { f.router.send(action.signal, f.router.snapshot()) }
        f.settingsError = IOException("corrupt settings")
        assertThrows(IOException::class.java) { f.router.snapshot() }
        assertEquals(0, f.phoneCalls.size)
        assertEquals(0, f.remoCalls.size)
    }

    @Test fun malformedBoundariesAndOversizedWaveformsStayRejectedWithoutNewGlobalOnRestrictions() {
        val f = Fixture()
        listOf(listOf(0, 400, 600), listOf(800, 400, 0), listOf(1_999_999, 1)).forEach { data ->
            assertThrows(PhoneIrException::class.java) { f.router.prepare(action.copy(signal = action.signal.copy(data = data)), f.router.snapshot()) }
        }
        // Existing generic phone validation does not prohibit every long ON; device-specific guards remain in the executor.
        val longOn = action.copy(signal = action.signal.copy(data = listOf(25_000, 400, 600)))
        assertEquals(longOn.signal, f.router.prepare(longOn, f.router.snapshot()))
        assertEquals(0, f.remoCalls.size)
    }

    @Test fun commonApiUsesTheRoutedTransportOnceAndCachesAmbiguousFailuresWithoutPhoneFallback() {
        val f = Fixture()
        val api = f.api()
        val catalog = api.catalog().devices.single()
        assertTrue(catalog.actions.single().canSend)
        assertFalse(catalog.actions.single().supportsRepeat)
        assertNotEquals(remoteControlDeviceRevision(f.device), catalog.revision)
        f.remoError = IOException("response disappeared after request")
        val id = newRemoteControlRequestId(f.now)
        val result = api.press(f.device.id, action.id, id, catalog.revision)
        assertEquals(RemoteControlStatus.INDETERMINATE, result.status)
        assertTrue(result.emitted)
        assertEquals(InfraredTransmitSource.NATURE_REMO, result.transmitSource)
        f.remoError = null
        assertEquals(result.copy(replayed = true), api.press(f.device.id, action.id, id, catalog.revision))
        assertEquals(1, f.remoCalls.size)
        assertEquals(0, f.phoneCalls.size)
    }

    @Test fun remoHttpErrorReportsTheStatusAndDoesNotResend() {
        val f = Fixture()
        f.remoError = RemoException("private response", kind = RemoErrorKind.HTTP, httpStatus = 400)
        val id = newRemoteControlRequestId(f.now)
        val api = f.api()
        val result = api.press(f.device.id, action.id, id)
        assertEquals(RemoteControlStatus.INDETERMINATE, result.status)
        assertTrue(result.emitted)
        assertTrue(result.message.contains("Nature RemoがHTTP 400を返しました。"))
        assertFalse(result.message.contains("private response"))
        assertEquals(result.copy(replayed = true), api.press(f.device.id, action.id, id))
        assertEquals(1, f.remoCalls.size)
        assertTrue(f.phoneCalls.isEmpty())
    }

    @Test fun successfulRegisteredButtonReportsTheActualSourceEvenAfterSettingsChange() {
        val f = Fixture()
        val api = f.api()
        val id = newRemoteControlRequestId(f.now)
        val result = api.press(f.device.id, action.id, id)
        assertTrue(result.ok)
        assertEquals(InfraredTransmitSource.NATURE_REMO, result.transmitSource)
        f.settings = InfraredTransmitSettings()
        assertEquals(result.copy(replayed = true), api.press(f.device.id, action.id, id))
        assertEquals(1, f.remoCalls.size)
        assertEquals(0, f.phoneCalls.size)
    }

    @Test fun catalogRevisionAndTheFinalSnapshotGuardRejectReroutingBeforeStateOrEmission() {
        val f = Fixture()
        val api = f.api()
        val before = api.catalog().devices.single().revision
        f.settings = remo.copy(remoHost = "192.168.1.6")
        assertEquals(RemoteControlStatus.CONFLICT, api.press(f.device.id, action.id, newRemoteControlRequestId(f.now), before).status)
        f.snapshotCalls = 0
        f.changeSnapshotAt = 2
        assertEquals(RemoteControlStatus.CONFLICT, api.press(f.device.id, action.id, newRemoteControlRequestId(f.now)).status)
        assertEquals(0, f.remoCalls.size)
        assertEquals(0, f.phoneCalls.size)
    }

    @Test fun typedAcAndSavedActionsHaveTheSameRouteAndAcQualityGuardsRemainInForce() {
        val f = Fixture()
        f.device = f.device.copy(category = "エアコン", remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val api = f.api()
        val state = ToshibaAcState(power = true, temperatureC = 26.5)
        val sent = api.setAcState(f.device.id, state, newRemoteControlRequestId(f.now))
        assertTrue(sent.ok)
        assertEquals(InfraredTransmitSource.NATURE_REMO, sent.transmitSource)
        assertEquals(ToshibaAcSavedState(state, state), f.saved)
        assertEquals(toshibaAcSignal(state).data, f.remoCalls.single().second.data + f.remoQuietIntervals.single())
        f.device = f.device.copy(actions = listOf(action.copy(signal = action.signal.copy(data = listOf(65535, 400, 600)))))
        val rejected = api.press(f.device.id, action.id, newRemoteControlRequestId(f.now))
        assertEquals(RemoteControlStatus.REJECTED, rejected.status)
        assertNull(rejected.transmitSource)
        assertEquals(1, f.remoCalls.size)
        assertEquals(0, f.phoneCalls.size)
    }

    @Test fun canonicalToshibaStatesUseImplicitFinalQuietOnlyOnRemo() {
        val f = Fixture()
        val state = ToshibaAcState(power = true, mode = ToshibaAcMode.HEAT, temperatureC = 27.0)
        val canonical = toshibaAcSignal(state)
        val withoutFinalSilence = canonical.copy(data = canonical.data.dropLast(1))
        val otherTemperature = toshibaAcSignal(state.copy(temperatureC = 27.5))
        val otherFan = toshibaAcSignal(state.copy(fan = ToshibaAcFan.QUIET))
        val remoSnapshot = f.router.snapshot()
        val savedAction = action.copy(signal = canonical)
        assertEquals(canonical, f.router.prepare(savedAction, remoSnapshot))

        f.router.send(canonical, remoSnapshot)
        f.router.send(withoutFinalSilence, remoSnapshot)
        f.router.send(otherTemperature, remoSnapshot)
        f.router.send(otherFan, remoSnapshot)
        assertEquals(listOf(withoutFinalSilence, withoutFinalSilence,
            otherTemperature.copy(data = otherTemperature.data.dropLast(1)), otherFan.copy(data = otherFan.data.dropLast(1))),
            f.remoCalls.map { it.second })
        assertEquals(listOf(109_455, 0, 109_455, 109_455), f.remoQuietIntervals)
        assertTrue(f.phoneCalls.isEmpty())
        assertEquals(300, savedAction.signal.data.size)

        f.settings = InfraredTransmitSettings()
        f.phoneIr = PhoneIrCapabilities(true, listOf(38_000..38_000))
        f.router.send(canonical, f.router.snapshot())
        assertEquals(listOf(canonical), f.phoneCalls)
    }

    @Test fun fractionalQuietHeatingPreservesTheCompleteCarrierTimelineAndUnknownWaves() {
        val f = Fixture()
        for (halfDegrees in 34..60) for (mode in ToshibaAcMode.entries) for (fan in ToshibaAcFan.entries) {
            val state = normalizeToshibaAcState(ToshibaAcState(true, mode, halfDegrees / 2.0, fan))
            val canonical = toshibaAcSignal(state)
            f.router.send(canonical, f.router.snapshot())
            val actual = f.remoCalls.last().second
            val quiet = f.remoQuietIntervals.last()
            assertEquals(canonical.data, actual.data + quiet)
            assertEquals(canonical.data.sumOf { it.toLong() }, actual.data.sumOf { it.toLong() } + quiet)
            assertTrue(actual.data.size % 2 == 1)
            assertEquals(canonical.freq, actual.freq)
        }
        val unknown = RemoSignal("us", 38, listOf(500, 109455))
        val altered = toshibaAcSignal(ToshibaAcState(true)).let {
            it.copy(data = it.data.toMutableList().apply { this[99] = 5486 })
        }
        for (signal in listOf(unknown, altered)) {
            f.router.send(signal, f.router.snapshot())
            assertEquals(signal, f.remoCalls.last().second)
            assertEquals(0, f.remoQuietIntervals.last())
        }
        assertTrue(f.phoneCalls.isEmpty())
    }

    private inner class Fixture {
        val now = 1_000_000L
        var settings = remo
        var settingsError: Exception? = null
        var remoError: Exception? = null
        var device = IrRemoteDevice("device", "機器", "その他", listOf(action))
        var saved = ToshibaAcSavedState(ToshibaAcState())
        var phoneIr = noIr
        val phoneCalls = mutableListOf<RemoSignal>()
        val remoCalls = mutableListOf<Pair<String, RemoSignal>>()
        val remoQuietIntervals = mutableListOf<Int>()
        var snapshotCalls = 0
        var changeSnapshotAt: Int? = null
        val router = InfraredTransmitRouter(
            loadSettings = { settingsError?.let { throw it }; settings },
            phoneCapabilities = { phoneIr },
            phoneTransmit = { phoneCalls.add(it) },
            remoTransmit = { endpoint, signal, additionalQuietUs ->
                remoCalls.add(endpoint to signal)
                remoQuietIntervals.add(additionalQuietUs)
                remoError?.let { throw it }
            },
        )
        fun api() = RemoteControlApi(RemoteControlPorts(
            loadDevices = { listOf(device) },
            capabilities = { throw AssertionError("Remo output must not query the phone IR hardware") },
            transmit = { phoneCalls.add(it) },
            loadAcState = { saved }, saveAcState = { _, state -> saved = state },
            loadAcAuxState = { ToshibaAcAuxSavedState() }, saveAcAuxState = { _, _ -> },
            transmitSnapshot = {
                snapshotCalls++
                if (snapshotCalls == changeSnapshotAt) settings = remo.copy(remoHost = "192.168.1.7")
                router.snapshot()
            },
            transmitRouted = { snapshot, signal -> router.send(signal, snapshot) },
        ), RemoteControlCoordinator { now })
    }
}
