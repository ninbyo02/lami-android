package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import androidx.datastore.preferences.PreferencesProto
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PANASONIC_LIGHTING_DAILY_OPERATIONS
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.PhoneIrCapabilities
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlCoordinator
import io.github.ninbyo02.lami.infrared.RemoteControlPorts
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.ToshibaAcAuxSavedState
import io.github.ninbyo02.lami.infrared.ToshibaAcSavedState
import io.github.ninbyo02.lami.infrared.ToshibaAcState
import io.github.ninbyo02.lami.infrared.identifyPanasonicLightingPreset
import io.github.ninbyo02.lami.infrared.newRemoteControlRequestId
import io.github.ninbyo02.lami.infrared.panasonicLightingSignal
import io.github.ninbyo02.remotest.RemoSignal
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in real selected NPU model; every catalog, state and infrared boundary stays in memory. */
@RunWith(AndroidJUnit4::class)
class RemoteControlNpuPlannerInstrumentedTest {
    @Test(timeout = 180_000)
    fun selectedRealModelPlansLightingOffAndFullOnThroughTheProductionHelperWithoutPhysicalIr() = runBlocking {
        assumeTrue("Explicit real-planner opt-in is required.",
            InstrumentationRegistry.getArguments().getString("realPlannerModel") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = JSONObject().put("real_model", true).put("real_infrared", false)
            .put("fixture_catalog_only", true).put("passed", false).put("stage", "settings_preflight")
            .put("npu_requested_max_output_tokens", RemoteControlPlannerPolicy.NPU_REQUESTED_MAX_OUTPUT_TOKENS)
        try {
            runScenario(context, report)
        } finally {
            File(context.getExternalFilesDir(null), "remote-control-real-planner.json").writeText(report.toString(2))
        }
    }

    private suspend fun runScenario(context: Context, report: JSONObject) {
        // SettingsPreferences deliberately uses a separate store under AndroidJUnitRunner.
        // Read just the selected path from the real protobuf without creating a DataStore writer.
        val settings = File(context.filesDir, "datastore/ollama_settings.preferences_pb")
        val beforeSettings = digest(settings)
        val path = settings.inputStream().use { stream ->
            PreferencesProto.PreferenceMap.parseFrom(stream).getPreferencesOrThrow("local_base_model_file_path").string
        }
        val selectedModel = File(path)
        report.put("stage", "model_preflight")
        assertTrue("The selected NPU model must be readable.", selectedModel.isFile && selectedModel.canRead() && selectedModel.length() > 0)
        val modelSize = selectedModel.length()
        val modelModified = selectedModel.lastModified()
        val active = AtomicBoolean(true)
        val sent = CopyOnWriteArrayList<RemoSignal>()
        val device = IrRemoteDevice(UUID.randomUUID().toString(), "照明", "照明",
            PANASONIC_LIGHTING_DAILY_OPERATIONS.map { operation ->
                IrRemoteAction(UUID.randomUUID().toString(), operation.label,
                    panasonicLightingSignal(operation, 1, 38), IrPlaybackMode.ORIGINAL,
                    signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
            }, RemoteModel.PANASONIC_HK9488.id)
        val api = RemoteControlApi(RemoteControlPorts(
            loadDevices = { listOf(device) },
            capabilities = { PhoneIrCapabilities(true, listOf(38_000..38_000)) },
            transmit = { signal -> sent += signal.copy(data = signal.data.toList()) },
            loadAcState = { ToshibaAcSavedState(ToshibaAcState()) },
            saveAcState = { _, _ -> error("Lighting must not modify AC settings.") },
            loadAcAuxState = { ToshibaAcAuxSavedState() },
            saveAcAuxState = { _, _ -> error("Lighting must not modify AC auxiliary settings.") },
            isRequestValid = { active.get() },
        ), RemoteControlCoordinator())
        val records = JSONArray()
        report.put("model_name", selectedModel.name).put("stage", "real_inference")
        try {
            withTimeout(120_000) {
                RemoteControlChatModelLease.run {
                    try {
                    NpuKotlinConversationProductRoute.reset("remote-control-real-planner-test-start")
                    for ((command, expected) in listOf("照明を消して" to PanasonicLightingOperation.OFF,
                        "照明を全灯にして" to PanasonicLightingOperation.FULL_ON)) {
                        val outputs = JSONArray()
                        val model = RemoteControlChatModel { prompt ->
                            val result = generateRemoteControlNpuPlan(context, path, prompt)
                            // All text here originates from this synthetic catalog, never private chats.
                            outputs.put(JSONObject().put("length", result.length).put("fixture_response", result))
                            result
                        }
                        val before = sent.size
                        val result = RemoteControlChatAgent(ApiRemoteControlChatTools(api), model, { active.get() })
                            .run(command, newRemoteControlRequestId())
                        records.put(JSONObject().put("command", command).put("rounds", result.rounds)
                            .put("write_attempted", result.writeAttempted).put("emitted", result.emitted)
                            .put("status", result.statusLabel).put("message", result.message)
                            .put("expected_operation", expected.name)
                            .put("fake_operation", if (sent.size > before)
                                identifyPanasonicLightingPreset(sent.last())?.operation?.name ?: JSONObject.NULL else JSONObject.NULL)
                            .put("responses", outputs))
                        assertTrue("Real planner did not produce a single fake transmission: ${result.statusLabel}: ${result.message}",
                            result.writeAttempted && result.emitted)
                        assertEquals("A single instruction must produce exactly one fake transmission.", before + 1, sent.size)
                        assertEquals("The real model chose the wrong registered operation.", expected,
                            identifyPanasonicLightingPreset(sent.last())?.operation)
                        assertEquals("送信処理済み（受信未確認）", result.statusLabel)
                    }
                    } finally {
                        active.set(false)
                        withContext(NonCancellable + Dispatchers.IO) {
                            NpuKotlinConversationProductRoute.reset("remote-control-real-planner-test-finished")
                        }
                    }
                }
            }
            report.put("passed", true).put("stage", "complete")
        } catch (failure: RemoteControlPlannerException) {
            report.put("failure_category", failure.category.name).put("failure_code", failure.safeReasonCode)
            throw failure
        } finally {
            active.set(false)
            report.put("records", records).put("fake_ir_count", sent.size)
            val settingsUnchanged = beforeSettings == digest(settings)
            val modelUnchanged = modelSize == selectedModel.length() && modelModified == selectedModel.lastModified()
            report.put("settings_unchanged", settingsUnchanged).put("model_unchanged", modelUnchanged)
            if (!settingsUnchanged || !modelUnchanged) report.put("passed", false).put("stage", "preservation_failed")
            assertTrue("The selected model settings were modified.", settingsUnchanged)
            assertTrue("The selected model file was modified.", modelUnchanged)
        }
    }

    private fun digest(file: File): String = MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
}
