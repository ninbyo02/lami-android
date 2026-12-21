package io.github.ninbyo02.lami.ui.screens.home

import android.os.SystemClock
import io.github.ninbyo02.lami.infrared.*
import io.github.ninbyo02.remotest.RemoSignal
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ScopedRemoteControlChatToolsTest {
    @Test fun shortReferencesAreStableWithinTheAdapterAndDoNotChangeThePublicCatalogOrSavedData() {
        val f = Fixture()
        val before = InfraredRemoteJson.encode(f.devices)
        val first = f.tools.catalog().devices
        val second = f.tools.catalog().devices
        assertEquals(first, second)
        assertEquals(listOf("d1", "d2"), first.map { it.id })
        assertEquals(listOf("a1", "a2"), first.flatMap { it.actions }.map { it.id })
        assertEquals(listOf("r1", "r2"), first.map { it.revision })
        first.forEach { device -> assertTrue(device.actions.all { it.deviceRevision == device.revision }) }
        assertEquals(f.devices.map { it.id }, f.api.catalog().devices.map { it.id })
        assertEquals(f.devices.flatMap { it.actions }.map { it.id }, f.api.catalog().devices.flatMap { it.actions }.map { it.id })
        assertEquals(before, InfraredRemoteJson.encode(f.devices))
        assertTrue(f.transmissions.isEmpty())
    }

    @Test fun validReferencesResolveToTheExactSavedActionAndTheCommonApiStillMemoizesTheRequest() {
        val f = Fixture()
        val device = f.tools.catalog().devices.first()
        val id = newRemoteControlRequestId()
        val result = f.tools.press(device.id, device.actions.single().id, id, device.revision)
        assertTrue(result.ok)
        assertEquals(listOf(f.devices.first().actions.single().signal), f.transmissions)
        assertEquals(result.copy(replayed = true), f.tools.press(device.id, device.actions.single().id, id, device.revision))
        assertEquals(1, f.transmissions.size)
    }

    @Config(instrumentedPackages = ["io.github.ninbyo02.lami.infrared"])
    @LooperMode(LooperMode.Mode.LEGACY)
    @Test fun expiredRequestsCannotBeResentAfterWallClockRollback() {
        val f = Fixture()
        val device = f.tools.catalog().devices.first()
        val action = device.actions.single()
        val wallTime = 1_800_000_000_000L
        val expiry = TimeUnit.MINUTES.toMillis(15) + 1
        // In legacy mode Robolectric allows the wall clock to change independently of elapsed time.
        ShadowSystemClock.setNanoTime(TimeUnit.MILLISECONDS.toNanos(wallTime))
        val issuedAt = SystemClock.elapsedRealtime()
        val requestId = newRemoteControlRequestId()
        assertTrue(f.tools.press(device.id, action.id, requestId, device.revision).ok)
        assertEquals(1, f.transmissions.size)

        ShadowSystemClock.advanceBy(expiry, TimeUnit.MILLISECONDS)
        ShadowSystemClock.setNanoTime(TimeUnit.MILLISECONDS.toNanos(wallTime + expiry))
        // A new operation triggers cleanup of the expired request's cached result.
        assertTrue(f.tools.press(device.id, action.id, newRemoteControlRequestId(), device.revision).ok)
        assertEquals(RemoteControlStatus.REJECTED, f.tools.press(device.id, action.id, requestId, device.revision).status)
        assertEquals(2, f.transmissions.size)

        ShadowSystemClock.setNanoTime(TimeUnit.MILLISECONDS.toNanos(wallTime))
        assertEquals(wallTime, ShadowSystemClock.currentTimeMillis())
        assertEquals(issuedAt + expiry, SystemClock.elapsedRealtime())
        val replay = f.tools.press(device.id, action.id, requestId, device.revision)
        assertEquals(RemoteControlStatus.REJECTED, replay.status)
        assertFalse(replay.emitted)
        assertEquals(2, f.transmissions.size)

        assertTrue(f.tools.press(device.id, action.id, newRemoteControlRequestId(), device.revision).ok)
        assertEquals(3, f.transmissions.size)
    }

    @Test fun unknownCrossDeviceAndRealIdentifiersAreNeverFallbacksForScopedReferences() {
        val f = Fixture()
        val first = f.tools.catalog().devices[0]
        val second = f.tools.catalog().devices[1]
        val real = f.api.catalog().devices.first()
        val invalid = listOf(
            Triple("d999", first.actions.single().id, first.revision),
            Triple(first.id, "a999", first.revision),
            Triple(first.id, first.actions.single().id, "r999"),
            Triple(second.id, first.actions.single().id, second.revision),
            Triple(first.id, first.actions.single().id, second.revision),
            Triple(real.id, first.actions.single().id, first.revision),
            Triple(first.id, real.actions.single().id, first.revision),
            Triple(first.id, first.actions.single().id, real.revision),
        )
        invalid.forEach { (device, action, revision) ->
            val result = f.tools.press(device, action, newRemoteControlRequestId(), revision)
            assertEquals(RemoteControlStatus.REJECTED, result.status)
            assertFalse(result.emitted)
        }
        val unused = ApiRemoteControlChatTools(f.api)
        assertEquals(RemoteControlStatus.REJECTED,
            unused.press(first.id, first.actions.single().id, newRemoteControlRequestId(), first.revision).status)
        assertTrue(f.transmissions.isEmpty())
        assertTrue(f.states.isEmpty())
    }

    @Test fun changedRealRevisionGetsANewReferenceAndOldReferencesRemainStaleRatherThanBeingRetargeted() {
        val f = Fixture()
        val previous = f.tools.catalog().devices.first()
        val action = f.devices.first().actions.single()
        f.devices = f.devices.mapIndexed { index, device -> if (index == 0) device.copy(actions = listOf(
            action.copy(signal = RemoSignal("us", 38, listOf(1000, 450, 600))))) else device }
        // Even before a refresh, reverse mapping retains the old real revision for the API guard.
        assertEquals(RemoteControlStatus.CONFLICT,
            f.tools.press(previous.id, previous.actions.single().id, newRemoteControlRequestId(), previous.revision).status)
        val current = f.tools.catalog().devices.first()
        assertEquals(previous.id, current.id)
        assertEquals(previous.actions.single().id, current.actions.single().id)
        assertNotEquals(previous.revision, current.revision)
        assertEquals(current.revision, current.actions.single().deviceRevision)
        assertEquals(RemoteControlStatus.CONFLICT,
            f.tools.press(previous.id, previous.actions.single().id, newRemoteControlRequestId(), previous.revision).status)
        assertTrue(f.tools.press(current.id, current.actions.single().id, newRemoteControlRequestId(), current.revision).ok)
        assertEquals(listOf(f.devices.first().actions.single().signal), f.transmissions)
    }

    @Test fun typedAcStateResolvesOnlyItsOwnDeviceAndRevisionAndRetainsTheFixedOperationIdentifier() {
        val f = Fixture(ac = true)
        val devices = f.tools.catalog().devices
        val target = devices.first()
        val state = ToshibaAcState(true, ToshibaAcMode.COOL, 26.5, ToshibaAcFan.AUTO)
        assertEquals("set_ac_state", target.typedAcOperationId)
        assertEquals(RemoteControlStatus.REJECTED,
            f.tools.setAcState(target.id, state, newRemoteControlRequestId(), devices[1].revision).status)
        assertEquals(RemoteControlStatus.REJECTED,
            f.tools.setAcState(f.devices.first().id, state, newRemoteControlRequestId(), target.revision).status)
        assertTrue(f.transmissions.isEmpty())
        assertTrue(f.tools.setAcState(target.id, state, newRemoteControlRequestId(), target.revision).ok)
        assertEquals(ToshibaAcSavedState(state, state), f.states[f.devices.first().id])
        assertEquals(listOf(toshibaAcSignal(state)), f.transmissions)
    }

    @Test fun realAgentCanUseShortReferencesWhileRetainingListingRevisionTargetAndOneWriteGuards() = runBlocking {
        val f = Fixture()
        f.devices = f.devices.take(1)
        val script = listOf(
            """{"tool":"list_devices","arguments":{"query":"照明"}}""",
            """{"tool":"list_actions","arguments":{"device_id":"d1","query":"消灯"}}""",
            """{"tool":"press","arguments":{"device_id":"d1","operation_id":"a1","device_revision":"r1"}}""",
        )
        var calls = 0
        val prompts = mutableListOf<String>()
        val model = RemoteControlChatModel { prompt -> prompts.add(prompt); script[calls++] }
        val requestId = newRemoteControlRequestId()
        val result = RemoteControlChatAgent(f.tools, model, { true }).run("照明を消して", requestId)
        assertTrue(result.writeAttempted)
        assertTrue(result.emitted)
        assertEquals(requestId, result.requestId)
        assertEquals(3, calls)
        assertEquals(1, f.transmissions.size)
        f.devices.forEach { device ->
            assertTrue(prompts.none { it.contains(device.id) || it.contains(remoteControlDeviceRevision(device)) })
            device.actions.forEach { action -> assertTrue(prompts.none { it.contains(action.id) }) }
        }
    }

    private class Fixture(ac: Boolean = false) {
        var devices = listOf(
            IrRemoteDevice("f21509dc-a667-41d1-a79e-b51a23ad230a", "リビング照明", if (ac) "エアコン" else "照明",
                listOf(IrRemoteAction("bbba5552-9914-4864-8f81-01344b69b553", "消灯", RemoSignal("us", 38, listOf(900, 450, 600)))),
                remoteModelId = if (ac) RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id else null),
            IrRemoteDevice("000138b1-4519-4abf-9b09-9e2fcb3c527e", "寝室照明", "照明",
                listOf(IrRemoteAction("b9745099-bf3d-41b6-b064-759b0dde23cc", "消灯", RemoSignal("us", 38, listOf(1100, 450, 600))))),
        )
        val states = mutableMapOf<String, ToshibaAcSavedState>()
        val transmissions = mutableListOf<RemoSignal>()
        val api = RemoteControlApi(RemoteControlPorts(
            loadDevices = { devices },
            capabilities = { PhoneIrCapabilities(true, listOf(38_000..38_000)) },
            transmit = { transmissions.add(it) },
            loadAcState = { states[it] ?: ToshibaAcSavedState(ToshibaAcState()) },
            saveAcState = { id, state -> states[id] = state },
            loadAcAuxState = { ToshibaAcAuxSavedState() },
            saveAcAuxState = { _, _ -> error("Auxiliary state must be preserved") },
        ), RemoteControlCoordinator())
        val tools = ApiRemoteControlChatTools(api)
    }
}
