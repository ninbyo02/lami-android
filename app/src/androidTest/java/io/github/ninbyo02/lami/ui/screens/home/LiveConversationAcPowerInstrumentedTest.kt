package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.*
import io.github.ninbyo02.remotest.RemoSignal
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Current registration and authorization; cloud, IR and saved settings are all memory-only fakes. */
@RunWith(AndroidJUnit4::class)
class LiveConversationAcPowerInstrumentedTest {
    @Test(timeout = 120_000)
    fun exactPowerOnUsesTheLinkedPresetWhileHalfDegreesAndPermissionsArePreserved(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveAcPower") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val before = prefs.all.toMap()
        val devices = InfraredRemoteStore(prefs)
        val ac = devices.load().single { it.category == "エアコン" }
        val states = ToshibaAcStateStore(context)
        val original = states.get(ac.id)
        val cloudStore = NatureCloudAcStopStore(context)
        val bindingRevision = cloudStore.load(ac.id)?.revision
        val compatible = cloudStore.prefersCompatibleIr(ac.id)
        val settings = InfraredTransmitSettingsStore(context)
        val output = infraredTransmitSnapshot(settings.load())
        assumeTrue("Requires the existing retained link and compatible control mode",
            bindingRevision != null && compatible && output.source == InfraredTransmitSource.NATURE_REMO)
        val whole = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.0, ToshibaAcFan.HIGH)
        val shadow = AtomicReference(ToshibaAcSavedState(whole, whole))
        val cloud = CopyOnWriteArrayList<ToshibaAcState>()
        val ir = CopyOnWriteArrayList<RemoSignal>()
        val rows = CopyOnWriteArrayList<String>()
        val factories = AtomicInteger()
        val coordinator = RemoteControlCoordinator()
        val phone = PhoneInfraredSender(context)
        val api: (() -> Boolean) -> RemoteControlApi = { active -> RemoteControlApi(RemoteControlPorts(
            loadDevices = devices::load, capabilities = phone::capabilities,
            transmit = { ir += it }, transmitRouted = { _, signal -> ir += signal },
            transmitSnapshot = { output }, isRequestValid = active,
            loadAcState = { shadow.get() }, saveAcState = { _, state -> shadow.set(state) },
            loadAcAuxState = { ToshibaAcAuxSavedState() }, saveAcAuxState = { _, _ -> error("No auxiliary writes") },
            cloudAc = { id -> if (id == ac.id) RemoteControlCloudAc(checkNotNull(bindingRevision),
                prepareState = { state -> { cloud += state } }, prepareFixedButton = { error("No fixed button") },
                compatibleStateIr = true) else null },
        ), coordinator) }
        val catalog = api { false }.catalog().devices
        val device = catalog.single { it.id == ac.id }
        val real = createAndroidRemoteControlApi(context) { false }.catalog().devices.single { it.id == ac.id }
        assertEquals(real.revision, device.revision)
        val store = RemoteChatPermissionStore(context)
        val permission = store.mode(device.id, device.revision)
        assumeTrue("Respect an explicit OFF permission", permission != RemoteChatPermissionMode.OFF)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val policy = RemoteControlConversationPolicy()
        val controller = InlineRemoteControlConversation(scope, api, {
            factories.incrementAndGet(); error("No generative model for a power command")
        }, InlineRemoteControlMessagePorts(
            { _, text -> rows += text }, { _, text, _ -> rows += text; rows.size }, { id, text, _ -> rows[id - 1] = text },
        ), policy = policy, permissions = RemoteChatPermissions(store::mode) { _, _ -> error("No permission writes") })
        val bridge = LiveConversationRemoteControl()
        val laya = LayaHomeTrial(context, scope, controller, null) { error("No lighting reply model") }
        val confirmer = scope.launch {
            controller.state.collect { it.remoteConfirmation?.let { pending -> controller.confirmRemoteOperation(7, pending.id) } }
        }
        val report = JSONObject().put("physical_ir", false).put("physical_http", false)
            .put("chat_database", false).put("permission", permission?.name ?: "CONFIRM_UNSET")
        val cases = JSONArray()
        report.put("cases", cases)
        suspend fun run(text: String, expected: ToshibaAcState, cloudExpected: Boolean?, sends: Int = 1) {
            val cloudBefore = cloud.size
            val irBefore = ir.size
            var answer: String? = null
            val route = policy.routeLiveRemoteControl(text, catalog, System.currentTimeMillis())
            assertTrue(withTimeout(15_000) { bridge.run(controller, route, text, 7, { true },
                operationBlockReason = { laya.liveOperationBlockReason(route, catalog) }, reply = { answer = it }) })
            val cloudDelta = cloud.size - cloudBefore
            val irDelta = ir.size - irBefore
            cases.put(JSONObject().put("utterance", text).put("fake_cloud_sends", cloudDelta)
                .put("fake_ir_sends", irDelta).put("temperature_c", shadow.get().desired.temperatureC).put("reply", answer))
            assertEquals(sends, cloudDelta + irDelta)
            assertEquals(expected, shadow.get().desired)
            if (sends == 0) {
                assertTrue(answer!!.contains("送信は行っていません"))
                assertFalse(answer!!.contains("受け付けました"))
            } else {
                assertEquals(if (cloudExpected == true) 1 else 0, cloudDelta)
                assertEquals(if (cloudExpected == false) 1 else 0, irDelta)
                assertEquals(expected, if (cloudExpected == true) cloud.last() else identifyToshibaAcState(ir.last()))
                assertTrue(answer!!.contains(if (cloudExpected == true) "Nature API" else "Nature Remo"))
                assertEquals(expected, shadow.get().lastSent)
            }
            assertEquals(device.revision, api { false }.catalog().devices.single { it.id == ac.id }.revision)
        }
        try {
            run("エアコンをオフにして", whole.copy(power = false), cloudExpected = true)
            run("エアコンをオンにして", whole, cloudExpected = true)
            run("エアコンをオンにして", whole, cloudExpected = true)
            val half = whole.copy(temperatureC = 27.5)
            shadow.set(ToshibaAcSavedState(half.copy(power = false), half.copy(power = false)))
            run("エアコンをオンにして", half, cloudExpected = false)
            run("エアコン暖房27度にしてこれ。", half, cloudExpected = null, sends = 0)
            assertEquals(0, factories.get())
            assertTrue(before == prefs.all)
            assertEquals(original, states.get(ac.id))
            assertEquals(permission, store.mode(device.id, device.revision))
            assertEquals(output, infraredTransmitSnapshot(settings.load()))
            report.put("passed", true).put("generative_model_factories", factories.get())
                .put("registration_unchanged", true).put("ac_settings_unchanged", true).put("permissions_unchanged", true)
        } catch (failure: Throwable) {
            report.put("failure", failure.toString()); throw failure
        } finally {
            confirmer.cancel(); bridge.cancel(); laya.cancelObservation(); controller.close(); scope.cancel()
            File(context.filesDir, "live-ac-power-result.json").writeText(report.toString(2))
        }
    }
}
