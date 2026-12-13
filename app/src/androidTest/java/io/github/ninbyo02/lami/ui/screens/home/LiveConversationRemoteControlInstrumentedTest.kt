package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.os.SystemClock
import androidx.datastore.preferences.PreferencesProto
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.readGenieXDeviceCapabilities
import io.github.ninbyo02.lami.infrared.*
import io.github.ninbyo02.lami.laya.LayaChatTrial
import io.github.ninbyo02.lami.laya.LayaTrialMode
import io.github.ninbyo02.lami.ui.screens.settings.GenieXModelSelection
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelRoutingSettings
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import io.github.ninbyo02.remotest.RemoSignal
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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

/** Real Laya and current catalog/permissions; no generative model, database writes or physical send. */
@RunWith(AndroidJUnit4::class)
class LiveConversationRemoteControlInstrumentedTest {
    @Test(timeout = 240_000)
    fun liveLightingCommandsUseLayaAndRegisteredButtonsWithoutGenerativeModelOrPhysicalIr(): Unit = runBlocking {
        assumeTrue("Opt in with -e liveRemoteControl true",
            InstrumentationRegistry.getArguments().getString("liveRemoteControl") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("This diagnostic requires the production lighting gate", LayaTrialMode.LIGHTING, LayaChatTrial.mode(context))
        assertTrue("The installed APK must contain the real Laya runtime", LayaChatTrial.hasPackagedNativeLibraries(context))
        val preferences = File(context.filesDir, "datastore/ollama_settings.preferences_pb").inputStream().use {
            PreferencesProto.PreferenceMap.parseFrom(it)
        }
        val selected = preferences.getPreferencesOrThrow("geniex_selected_model_path").string
        val model = GenieXModel.fromJson(JSONObject(preferences.getPreferencesOrThrow("geniex_models").string).getJSONObject(selected))
        val settings = LocalModelRoutingSettings(genieX = GenieXModelSelection(shared = model, sharedExplicit = true),
            preferredBackend = PreferredBackendDryRunSetting.fromStorage(preferences.preferencesMap["lami_dev_preferred_backend_dry_run"]?.string))
        val route = requireNotNull(resolveConfiguredGenieXRoute(settings, readGenieXDeviceCapabilities(context), false))
        val irPreferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val before = irPreferences.all.toMap()
        val store = InfraredRemoteStore(irPreferences)
        val permissionStore = RemoteChatPermissionStore(context)
        val permissions = RemoteChatPermissions(permissionStore::mode) { _, _ -> error("No permission writes") }
        val capabilityReader = PhoneInfraredSender(context)
        val output = infraredTransmitSnapshot(InfraredTransmitSettingsStore(context).load())
        val coordinator = RemoteControlCoordinator()
        val sent = CopyOnWriteArrayList<RemoSignal>()
        val rows = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val policy = RemoteControlConversationPolicy()
        val modelFactories = AtomicInteger()
        val apiFactory: (() -> Boolean) -> RemoteControlApi = { active -> RemoteControlApi(RemoteControlPorts(
            loadDevices = store::load, capabilities = capabilityReader::capabilities,
            transmit = { sent += it.copy(data = it.data.toList()) },
            loadAcState = { ToshibaAcSavedState(ToshibaAcState()) }, saveAcState = { _, _ -> error("No AC writes") },
            loadAcAuxState = { ToshibaAcAuxSavedState() }, saveAcAuxState = { _, _ -> error("No AC writes") },
            isRequestValid = active,
            transmitSnapshot = { output },
            transmitRouted = { _, signal -> sent += signal.copy(data = signal.data.toList()) },
        ), coordinator) }
        val report = JSONObject().put("selected_chat_model", model.displayName).put("compute", route.compute.value)
            .put("laya_mode", LayaChatTrial.mode(context).name).put("laya_required", true)
            .put("physical_ir", false).put("physical_http", false).put("transmit_source", output.source.name)
            .put("chat_database", false).put("home_ui_exercised", false)
        val cases = JSONArray()
        report.put("cases", cases)
        val controller = InlineRemoteControlConversation(scope, apiFactory, {
            modelFactories.incrementAndGet()
            error("A basic lighting request must not create a model")
        }, InlineRemoteControlMessagePorts(
            insertUser = { _, text -> rows += text },
            insertAssistant = { _, text, _ -> rows += text; rows.size },
            updateAssistant = { id, text, _ -> rows[id - 1] = text },
        ), policy = policy, permissions = permissions)
        val laya = LayaHomeTrial(context, scope, controller, null) { error("No generative Laya reply model") }
        val bridge = LiveConversationRemoteControl()
        var gateCalls = 0
        // This is a simulated tap against fake transmission ports, with the actual permission policy.
        val confirmer = scope.launch {
            controller.state.collect { state ->
                state.remoteConfirmation?.let { controller.confirmRemoteOperation(7, it.id) }
            }
        }
        try {
            val light = apiFactory { false }.catalog().devices.single { it.category == "照明" }
            val originalMode = permissionStore.mode(light.id, light.revision)
            report.put("permission", originalMode?.name ?: "CONFIRM_UNSET")
            for ((text, operation) in listOf(
                "照明をオンにして。" to PanasonicLightingOperation.PREFERRED_ON,
                "照明を全灯にして。" to PanasonicLightingOperation.FULL_ON,
                "照明を消灯して。" to PanasonicLightingOperation.OFF,
                "照明を常夜灯にして。" to PanasonicLightingOperation.NIGHT_LIGHT,
            )) {
                val count = sent.size
                var answer: String? = null
                val command = policy.routeLiveRemoteControl(text, apiFactory { false }.catalog().devices, System.currentTimeMillis())
                assertTrue(command is RemoteControlConversationRoute.Operation)
                assertNotNull((command as RemoteControlConversationRoute.Operation).directLightingButton)
                val began = SystemClock.elapsedRealtime()
                var layaMs = -1L
                var blockReason: String? = null
                assertTrue(withTimeout(100_000) { bridge.run(controller, command, text, 7, { true },
                    operationBlockReason = {
                        gateCalls++
                        val started = SystemClock.elapsedRealtime()
                        laya.liveOperationBlockReason(command, apiFactory { false }.catalog().devices).also {
                            blockReason = it
                            layaMs = SystemClock.elapsedRealtime() - started
                        }
                    }, reply = { answer = it }) })
                val result = JSONObject().put("utterance", text).put("reply", answer).put("fake_sends", sent.size - count)
                    .put("elapsed_ms", SystemClock.elapsedRealtime() - began).put("laya_gate_ms", layaMs)
                    .put("laya_block_reason", blockReason ?: JSONObject.NULL)
                cases.put(result)
                assertNull(report.toString(), blockReason)
                assertTrue(layaMs >= 0)
                assertFalse(answer.isNullOrBlank())
                assertFalse(answer!!.contains("オンになっています"))
                if (originalMode == RemoteChatPermissionMode.OFF) {
                    assertEquals(0, sent.size - count)
                    assertTrue(answer!!.contains("チャット操作はオフ"))
                } else {
                    assertEquals(report.toString(), 1, sent.size - count)
                    assertEquals(operation, identifyPanasonicLightingPreset(sent.last())?.operation)
                    assertTrue(answer!!.contains(if (output.source == InfraredTransmitSource.PHONE) "信号を送りました" else "送信要求"))
                }
            }
            assertEquals(before, irPreferences.all)
            assertEquals(originalMode, permissionStore.mode(light.id, light.revision))
            assertEquals(0, modelFactories.get())
            assertEquals(4, gateCalls)
            report.put("generative_model_factories", modelFactories.get()).put("laya_gate_calls", gateCalls).put("registration_unchanged", true)
                .put("permissions_unchanged", true).put("passed", true)
        } catch (failure: Throwable) {
            report.put("failure", failure.toString())
            throw failure
        } finally {
            confirmer.cancel(); bridge.cancel(); laya.cancelObservation(); controller.close(); scope.cancel()
            File(context.filesDir, "live-remote-control-result.json").writeText(report.toString(2))
        }
    }
}
