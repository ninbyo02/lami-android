package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.os.SystemClock
import androidx.datastore.preferences.PreferencesProto
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlCoordinator
import io.github.ninbyo02.lami.infrared.RemoteControlPorts
import io.github.ninbyo02.lami.infrared.ToshibaAcAuxStateStore
import io.github.ninbyo02.lami.infrared.ToshibaAcStateStore
import io.github.ninbyo02.lami.infrared.identifyPanasonicLightingPreset
import io.github.ninbyo02.lami.infrared.newRemoteControlRequestId
import io.github.ninbyo02.remotest.RemoSignal
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit real-model reproduction against read-only registered data. Physical IR is never wired. */
@RunWith(AndroidJUnit4::class)
class RemoteControlRegisteredPlannerInstrumentedTest {
    @Test(timeout = 180_000)
    fun selectedRealModelPlansRegisteredLightingFullOnWithoutPhysicalIrOrPreferenceWrites() = runBlocking {
        assumeTrue("Explicit registered-planner opt-in is required.",
            InstrumentationRegistry.getArguments().getString("realRegisteredPlanner") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = JSONObject().put("real_model", true).put("real_registered_catalog", true)
            .put("real_infrared", false).put("passed", false).put("stage", "settings_preflight")
            .put("npu_requested_max_output_tokens", RemoteControlPlannerPolicy.NPU_REQUESTED_MAX_OUTPUT_TOKENS)
        try {
            val requested = InstrumentationRegistry.getArguments().getString("registeredOperation") ?: "full_on"
            val operation = RegisteredOperation.values().singleOrNull { it.argument == requested }
                ?: error("registeredOperation must be full_on, off or preferred_on")
            report.put("registered_operation", operation.argument).put("expected_operation", operation.expected.name)
            runScenario(context, report, operation)
        } finally {
            File(context.getExternalFilesDir(null), "remote-control-registered-planner.json")
                .writeText(report.toString(2))
        }
    }

    private suspend fun runScenario(context: Context, report: JSONObject, operation: RegisteredOperation) {
        val before = preferenceFiles(context)
        report.put("preferences_before", snapshotSummary(before))
        val active = AtomicBoolean(true)
        val sent = CopyOnWriteArrayList<RemoSignal>()
        val stateWrites = AtomicInteger()
        val rounds = JSONArray()
        report.put("command", operation.command).put("round_records", rounds)
        try {
            // Do not instantiate SettingsPreferences: AndroidJUnitRunner selects a test DataStore.
            val settings = File(context.filesDir, "datastore/ollama_settings.preferences_pb")
            val modelPath = settings.inputStream().use { stream ->
                PreferencesProto.PreferenceMap.parseFrom(stream)
                    .getPreferencesOrThrow("local_base_model_file_path").string
            }
            val modelFile = File(modelPath)
            report.put("stage", "model_preflight").put("model_name", modelFile.name)
            assertTrue("The currently selected NPU model must be readable.",
                modelFile.isFile && modelFile.canRead() && modelFile.length() > 0)
            val modelLength = modelFile.length()
            val modelModified = modelFile.lastModified()
            val store = InfraredRemoteStore(context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
            val acState = ToshibaAcStateStore(context)
            val auxiliary = ToshibaAcAuxStateStore(context)
            val capabilityReader = PhoneInfraredSender(context)
            val registered = store.load()
            assertTrue("This reproduction requires the user's registered devices.", registered.isNotEmpty())
            assertTrue("The requested registered lighting action is required.", registered.any { device ->
                device.category == "照明" && device.actions.any {
                    identifyPanasonicLightingPreset(it.signal)?.operation == operation.expected
                }
            })
            report.put("registered_device_count", registered.size)
                .put("registered_action_counts", JSONArray(registered.map { it.actions.size }))
            val api = RemoteControlApi(RemoteControlPorts(
                loadDevices = store::load,
                capabilities = capabilityReader::capabilities,
                // No real sender reference is retained by the API.
                transmit = { signal -> sent += signal.copy(data = signal.data.toList()) },
                loadAcState = acState::get,
                saveAcState = { _, _ -> stateWrites.incrementAndGet(); error("Read-only registered planner: AC state writes are forbidden.") },
                loadAcAuxState = auxiliary::get,
                saveAcAuxState = { _, _ -> stateWrites.incrementAndGet(); error("Read-only registered planner: auxiliary writes are forbidden.") },
                isRequestValid = active::get,
            ), RemoteControlCoordinator())
            val catalog = api.catalog()
            assertTrue("The registered catalog must be readable.", catalog.ok)
            report.put("phone_has_emitter", capabilityReader.capabilities().hasEmitter)
            report.put("stage", "real_inference")
            withTimeout(120_000) {
                RemoteControlChatModelLease.run {
                    try {
                        NpuKotlinConversationProductRoute.reset("remote-control-registered-planner-test-start")
                        val model = RemoteControlChatModel { prompt ->
                            val record = JSONObject().put("round", rounds.length() + 1)
                                .put("prompt_chars", prompt.length)
                                .put("history_results", safeHistoryResults(prompt))
                                .put("response_received", false)
                            rounds.put(record)
                            val started = SystemClock.elapsedRealtime()
                            try {
                                val response = generateRemoteControlNpuPlan(context, modelPath, prompt)
                                // Inputs contain only registered catalog meanings/scoped references;
                                // no real waveform, TV credential, chat history or model path is prompted.
                                record.put("response_received", true).put("response_length", response.length)
                                    .put("response", response)
                                response
                            } catch (failure: RemoteControlPlannerException) {
                                record.put("failure_category", failure.category.name)
                                    .put("failure_code", failure.safeReasonCode)
                                throw failure
                            } finally {
                                record.put("elapsed_ms", SystemClock.elapsedRealtime() - started)
                            }
                        }
                        val result = RemoteControlChatAgent(ApiRemoteControlChatTools(api), model, active::get)
                            .run(operation.command, newRemoteControlRequestId())
                        report.put("rounds", result.rounds).put("write_attempted", result.writeAttempted)
                            .put("emitted", result.emitted).put("status", result.statusLabel)
                            .put("message", result.message).put("diagnostic_code", result.diagnosticCode ?: JSONObject.NULL)
                            .put("fake_operation", sent.lastOrNull()?.let {
                                identifyPanasonicLightingPreset(it)?.operation?.name
                            } ?: JSONObject.NULL)
                        assertTrue("The real planner did not request one registered operation: ${result.statusLabel}",
                            result.writeAttempted && result.emitted)
                        assertEquals("An instruction must produce exactly one fake transmission.", 1, sent.size)
                        assertEquals("The planner selected a different registered operation.",
                            operation.expected, identifyPanasonicLightingPreset(sent.last())?.operation)
                        assertEquals("送信処理済み（受信未確認）", result.statusLabel)
                    } finally {
                        active.set(false)
                        withContext(NonCancellable + Dispatchers.IO) {
                            NpuKotlinConversationProductRoute.reset("remote-control-registered-planner-test-finished")
                        }
                    }
                }
            }
            assertEquals("No AC state write may even be attempted.", 0, stateWrites.get())
            assertEquals("Read-only model use must preserve the selected file.", modelLength, modelFile.length())
            assertEquals("Read-only model use must preserve the selected file timestamp.", modelModified, modelFile.lastModified())
            report.put("passed", true).put("stage", "complete")
        } catch (failure: RemoteControlPlannerException) {
            report.put("failure_category", failure.category.name).put("failure_code", failure.safeReasonCode)
            throw failure
        } finally {
            active.set(false)
            val after = preferenceFiles(context)
            val preserved = before == after
            report.put("preferences_after", snapshotSummary(after)).put("preferences_unchanged", preserved)
                .put("fake_ir_count", sent.size).put("state_write_attempts", stateWrites.get())
            if (!preserved) report.put("passed", false).put("stage", "preservation_failed")
            assertTrue("Read-only reproduction changed stored preferences; no automatic restore is performed.", preserved)
        }
    }

    /** Parse only bounded history result objects, never record the full model prompt or plan text. */
    private fun safeHistoryResults(prompt: String): JSONArray {
        val marker = "今回の読み取り履歴（実測状態・接続鍵・原波形は含みません）: "
        val offset = prompt.indexOf(marker)
        require(offset >= 0) { "The production prompt's history boundary changed." }
        val value = JSONTokener(prompt.substring(offset + marker.length)).nextValue()
        require(value is JSONArray && value.length() <= 2)
        return JSONArray(List(value.length()) { index ->
            safeHistoryValue(value.getJSONObject(index).getJSONObject("result"))
        })
    }

    private fun safeHistoryValue(value: Any?): Any = when (value) {
        is JSONObject -> JSONObject().also { result ->
            value.keys().asSequence().filter { it in HISTORY_KEYS }.forEach { key ->
                result.put(key, safeHistoryValue(value.get(key)))
            }
        }
        is JSONArray -> JSONArray(List(value.length()) { safeHistoryValue(value.get(it)) })
        is String -> value.take(500)
        is Number, is Boolean -> value
        else -> JSONObject.NULL
    }

    /** All preference files are read as bytes. Reports contain aggregate hashes, never values/paths. */
    private fun preferenceFiles(context: Context): Map<String, String> {
        val roots = listOf(
            "shared_prefs" to File(context.applicationInfo.dataDir, "shared_prefs"),
            "datastore" to File(context.filesDir, "datastore"),
        )
        return buildMap {
            roots.forEach { (kind, directory) ->
                directory.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }.forEach { file ->
                    put("$kind/${file.name}", sha256(file.readBytes()))
                }
            }
        }
    }

    private fun snapshotSummary(snapshot: Map<String, String>): JSONObject = JSONObject().apply {
        listOf("shared_prefs", "datastore").forEach { kind ->
            val selected = snapshot.filterKeys { it.startsWith("$kind/") }.toSortedMap()
            val canonical = selected.entries.joinToString("\n") { "${it.key}:${it.value}" }
            put("${kind}_sha256", sha256(canonical.toByteArray(Charsets.UTF_8)))
            put("${kind}_file_count", selected.size)
        }
        put("settings_pb_sha256", snapshot["datastore/ollama_settings.preferences_pb"] ?: JSONObject.NULL)
        put("infrared_preferences_sha256", snapshot["shared_prefs/${InfraredRemoteStore.PREFERENCES_NAME}.xml"] ?: JSONObject.NULL)
        put("ac_state_preferences_sha256", snapshot["shared_prefs/${ToshibaAcStateStore.PREFERENCES_NAME}.xml"] ?: JSONObject.NULL)
        put("ac_aux_preferences_sha256", snapshot["shared_prefs/${ToshibaAcAuxStateStore.PREFERENCES_NAME}.xml"] ?: JSONObject.NULL)
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private enum class RegisteredOperation(val argument: String, val command: String, val expected: PanasonicLightingOperation) {
        FULL_ON("full_on", "照明を全灯にして", PanasonicLightingOperation.FULL_ON),
        OFF("off", "照明を消して", PanasonicLightingOperation.OFF),
        PREFERRED_ON("preferred_on", "照明を普段の明るさで点灯して", PanasonicLightingOperation.PREFERRED_ON),
    }

    private companion object {
        val HISTORY_KEYS = setOf("total", "query_matched", "query_notice", "devices", "device_id", "name",
            "category", "supports_ac_state", "device_revision", "operations", "operation_id", "display_name",
            "can_send", "reason", "kind", "meaning", "ac_capabilities", "min_temperature_c", "max_temperature_c",
            "temperature_step_c", "modes", "fans", "forced_auto_fan_modes", "fan_mode_has_no_temperature",
            "request_target_device_id", "registered_action_count", "sendable_action_count")
    }
}
