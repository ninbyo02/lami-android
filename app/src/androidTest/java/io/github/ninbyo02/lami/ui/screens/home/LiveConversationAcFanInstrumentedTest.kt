package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.os.SystemClock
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

/** Real registration, route, permissions and live bridge; all sends and state writes stay in memory. */
@RunWith(AndroidJUnit4::class)
class LiveConversationAcFanInstrumentedTest {
    private data class Case(val text: String, val fan: ToshibaAcFan? = null, val emits: Boolean = false,
        val reset: ToshibaAcState? = null, val replyContains: String? = null)

    @Test(timeout = 120_000)
    fun liveFanRequestsUseTheRegisteredAcAndNeverGenerateAnUnverifiedReceipt(): Unit = runBlocking {
        assumeTrue("Opt in with -e liveAcFan true", InstrumentationRegistry.getArguments().getString("liveAcFan") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val irPreferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val before = irPreferences.all.toMap()
        val store = InfraredRemoteStore(irPreferences)
        val ac = store.load().single { it.category == "エアコン" }
        val realStates = ToshibaAcStateStore(context)
        val originalState = realStates.get(ac.id)
        val running = originalState.desired.copy(power = true, mode = ToshibaAcMode.HEAT, fan = ToshibaAcFan.QUIET)
        val memoryState = AtomicReference(ToshibaAcSavedState(running, running))
        val cloudStore = NatureCloudAcStopStore(context)
        val cloudRevision = cloudStore.load(ac.id)?.revision
        val compatibleIr = cloudStore.prefersCompatibleIr(ac.id)
        val sourceStore = InfraredTransmitSettingsStore(context)
        val output = infraredTransmitSnapshot(sourceStore.load())
        val coordinator = RemoteControlCoordinator()
        val sender = PhoneInfraredSender(context)
        val signals = CopyOnWriteArrayList<RemoSignal>()
        val cloudStates = CopyOnWriteArrayList<ToshibaAcState>()
        val rows = CopyOnWriteArrayList<String>()
        val factories = AtomicInteger()
        val api: (() -> Boolean) -> RemoteControlApi = { active -> RemoteControlApi(RemoteControlPorts(
            loadDevices = store::load, capabilities = sender::capabilities,
            transmit = { signals += it.copy(data = it.data.toList()) },
            transmitRouted = { _, signal -> signals += signal.copy(data = signal.data.toList()) },
            transmitSnapshot = { output }, isRequestValid = active,
            loadAcState = { memoryState.get() }, saveAcState = { _, value -> memoryState.set(value) },
            loadAcAuxState = { ToshibaAcAuxSavedState() }, saveAcAuxState = { _, _ -> error("No auxiliary writes") },
            cloudAc = { id -> if (id == ac.id && cloudRevision != null) RemoteControlCloudAc(cloudRevision,
                prepareState = { state -> { cloudStates += state } }, prepareFixedButton = { error("No fixed buttons") },
                compatibleStateIr = compatibleIr) else null },
        ), coordinator) }
        val catalog = api { false }.catalog().devices
        val device = catalog.single { it.id == ac.id }
        // Match production revisions so the current per-device permission applies unchanged.
        val actual = createAndroidRemoteControlApi(context) { false }.catalog().devices.single { it.id == ac.id }
        assertEquals(actual.revision, device.revision)
        assertTrue(device.supportsAcState)
        val permissionStore = RemoteChatPermissionStore(context)
        val originalPermission = permissionStore.mode(device.id, device.revision)
        val permissions = RemoteChatPermissions(permissionStore::mode) { _, _ -> error("No permission writes") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val policy = RemoteControlConversationPolicy()
        val controller = InlineRemoteControlConversation(scope, api, {
            factories.incrementAndGet(); error("Fan settings must not create a generative model")
        }, InlineRemoteControlMessagePorts(
            { _, text -> rows += text }, { _, text, _ -> rows += text; rows.size },
            { id, text, _ -> rows[id - 1] = text },
        ), policy = policy, permissions = permissions)
        val laya = LayaHomeTrial(context, scope, controller, null) { error("No lighting reply model") }
        val bridge = LiveConversationRemoteControl()
        val report = JSONObject().put("physical_ir", false).put("physical_http", false).put("chat_database", false)
            .put("transmit_source", output.source.name).put("cloud_linked", device.typedAcCapabilities?.cloudLinked)
            .put("permission", originalPermission?.name ?: "CONFIRM_UNSET")
        val results = JSONArray()
        report.put("cases", results)
        val confirmer = scope.launch {
            controller.state.collect { it.remoteConfirmation?.let { pending -> controller.confirmRemoteOperation(7, pending.id) } }
        }
        try {
            val cases = listOf(
                Case("エアコン風量台にして。", ToshibaAcFan.HIGH, true),
                Case("エアコンの風量を小にして", ToshibaAcFan.LOW, true),
                Case("エアコンの風量を中にして", ToshibaAcFan.MEDIUM, true),
                Case("エアコンの風量を1段上げて", ToshibaAcFan.HIGH, true),
                Case("エアコンの風量を2段下げて", ToshibaAcFan.LOW, true),
                Case("エアコンの風量を5にして", ToshibaAcFan.POWERFUL, true),
                Case("エアコンの風量を1にして", ToshibaAcFan.QUIET, true),
                Case("エアコンの風量を自動にして", ToshibaAcFan.AUTO, true),
                Case("エアコンの風量を上げて", replyContains = "1〜5"),
                Case("エアコン風量を不明にして", replyContains = "風量"),
                Case("エアコンの風量を調整して", replyContains = "風量"),
                Case("エアコンの風量を大にして", ToshibaAcFan.HIGH,
                    reset = running.copy(power = false), replyContains = "保存"),
                Case("エアコンの風量を上げて", reset = running.copy(fan = ToshibaAcFan.POWERFUL), replyContains = "1〜5"),
                Case("エアコンの風量を大にして", reset = running.copy(mode = ToshibaAcMode.AUTO, fan = ToshibaAcFan.AUTO), replyContains = "除湿・自動"),
            )
            for (case in cases) {
                case.reset?.let { memoryState.set(ToshibaAcSavedState(it, it)) }
                val previous = memoryState.get()
                val sentBefore = signals.size + cloudStates.size
                val transcript = checkNotNull(ChatLiveSpeechTranscript().finish(listOf(case.text)))
                val route = policy.routeLiveRemoteControl(transcript, catalog, System.currentTimeMillis())
                if (case.fan != null || case.replyContains in listOf("1〜5", "除湿・自動"))
                    assertNotNull(case.text, (route as? RemoteControlConversationRoute.Operation)?.directAcMode)
                var answer: String? = null
                val began = SystemClock.elapsedRealtime()
                assertTrue(withTimeout(15_000) { bridge.run(controller, route, transcript, 7, { true },
                    operationBlockReason = { laya.liveOperationBlockReason(route, catalog) }, reply = { answer = it }) })
                val sends = signals.size + cloudStates.size - sentBefore
                results.put(JSONObject().put("utterance", case.text).put("transcript", transcript)
                    .put("elapsed_ms", SystemClock.elapsedRealtime() - began).put("fake_sends", sends)
                    .put("fan", memoryState.get().desired.fan.name).put("reply", answer))
                val denied = route is RemoteControlConversationRoute.Operation && originalPermission == RemoteChatPermissionMode.OFF
                assertEquals(case.text, if (case.emits && !denied) 1 else 0, sends)
                assertFalse(answer.isNullOrBlank())
                assertFalse(answer!!.contains("風量「台」"))
                if (denied) {
                    assertEquals(previous, memoryState.get())
                    assertTrue(answer!!.contains("チャット操作はオフ"))
                } else if (case.fan != null) {
                    val expected = previous.desired.copy(fan = case.fan)
                    assertEquals(case.text, expected, memoryState.get().desired)
                    if (case.emits) {
                        assertEquals(expected, if (device.typedAcCapabilities?.cloudLinked == true) cloudStates.last()
                            else identifyToshibaAcState(signals.last()))
                        assertTrue(answer!!.contains(if (output.source == InfraredTransmitSource.PHONE) "送りました" else "送信要求"))
                    }
                } else assertEquals(previous, memoryState.get())
                if (!denied && case.replyContains != null) assertTrue(answer, answer!!.contains(case.replyContains))
            }
            assertTrue(before == irPreferences.all)
            assertEquals(originalState, realStates.get(ac.id))
            assertEquals(originalPermission, permissionStore.mode(device.id, device.revision))
            assertEquals(output, infraredTransmitSnapshot(sourceStore.load()))
            assertEquals(0, factories.get())
            report.put("generative_model_factories", factories.get()).put("registration_unchanged", true)
                .put("ac_settings_unchanged", true).put("permissions_unchanged", true).put("passed", true)
        } catch (failure: Throwable) {
            report.put("failure", failure.toString()); throw failure
        } finally {
            confirmer.cancel(); bridge.cancel(); laya.cancelObservation(); controller.close(); scope.cancel()
            File(context.filesDir, "live-ac-fan-result.json").writeText(report.toString(2))
        }
    }
}
