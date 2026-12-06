package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.os.SystemClock
import androidx.datastore.preferences.PreferencesProto
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlCoordinator
import io.github.ninbyo02.lami.infrared.RemoteControlPorts
import io.github.ninbyo02.lami.infrared.ToshibaAcAuxStateStore
import io.github.ninbyo02.lami.infrared.ToshibaAcStateStore
import io.github.ninbyo02.lami.infrared.identifyPanasonicLightingPreset
import io.github.ninbyo02.remotest.RemoSignal
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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

/** Real selected NPU model and registered catalog; all chat rows and transmissions are in memory. */
@RunWith(AndroidJUnit4::class)
class InlineRemoteControlRealPlannerInstrumentedTest {
    @Test(timeout = 300_000)
    fun realSelectedModelRoutesAndCompletesThreeInlineLightingRequestsWithoutPhysicalIrOrDatabaseAccess() = runBlocking {
        assumeTrue("Explicit inline real-planner opt-in is required.",
            InstrumentationRegistry.getArguments().getString("realInlinePlanner") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = JSONObject().put("real_model", true).put("real_registered_catalog", true)
            .put("real_infrared", false).put("real_chat_database", false)
            .put("home_ui_exercised", false).put("routing_controller_exercised", true)
            .put("passed", false).put("stage", "preflight")
        try { runScenario(context, report) }
        finally {
            File(context.getExternalFilesDir(null), "inline-remote-control-real-planner.json").writeText(report.toString(2))
        }
    }

    @Test(timeout = 300_000)
    fun layaSelectedLightingRequestReceivesAcknowledgmentExecutesAndReports() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val routeJson = args.getString("layaRouteJson")
        assumeTrue("Supply the result of the Laya device probe.", !routeJson.isNullOrBlank())
        val route = JSONObject(requireNotNull(routeJson))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val physical = args.getString("lightingFullOnPhysical") == "true"
        val report = JSONObject().put("laya_result", route).put("physical_ir_requested", physical)
            .put("real_model", true).put("real_registered_catalog", true)
            .put("real_chat_database", false).put("home_ui_exercised", false)
            .put("passed", false).put("stage", "preflight")
        try {
            assertEquals(LAYA_LIGHTING_REQUEST, route.getString("request"))
            assertEquals("device_action", route.getString("route"))
            assertTrue("The Laya probe must have measured HTP graph execution.", route.getDouble("qnn_graph_ms") > 0)
            runScenario(context, report, layaCase = true, physical = physical)
        } finally {
            File(context.getExternalFilesDir(null), "laya-lighting-round-trip.json").writeText(report.toString(2))
        }
    }

    private suspend fun runScenario(
        context: Context,
        report: JSONObject,
        layaCase: Boolean = false,
        physical: Boolean = false,
    ) {
        val before = preferenceFiles(context)
        val useRemoRoute = !layaCase && InstrumentationRegistry.getArguments().getString("plannerTransmitSource") == "remo"
        val outputSnapshot = if (useRemoRoute) io.github.ninbyo02.lami.infrared.InfraredTransmitSnapshot(
            io.github.ninbyo02.lami.infrared.InfraredTransmitSource.NATURE_REMO, "http://127.0.0.1:1/messages")
            else io.github.ninbyo02.lami.infrared.InfraredTransmitSnapshot()
        report.put("transmit_source", outputSnapshot.source.name).put("physical_http_requests", 0)
        report.put("preferences_before", snapshotSummary(before))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val rows = CopyOnWriteArrayList<Message>()
        val rowIds = AtomicInteger()
        val updates = ConcurrentHashMap<Int, AtomicInteger>()
        val sent = CopyOnWriteArrayList<RemoSignal>()
        val stateWrites = AtomicInteger()
        val attempts = AtomicInteger()
        val events = CopyOnWriteArrayList<String>()
        val acknowledgments = AtomicInteger()
        val modelFactories = AtomicInteger()
        val modelCalls = AtomicInteger()
        val replyCalls = AtomicInteger()
        val finishes = AtomicInteger()
        val records = JSONArray()
        val excluded = JSONArray()
        var controller: InlineRemoteControlConversation? = null
        report.put("records", records).put("excluded_requests", excluded)
        try {
            // Read the real model selection directly; no DataStore instance or database is opened.
            val settings = File(context.filesDir, "datastore/ollama_settings.preferences_pb")
            val configuredPath = settings.inputStream().use {
                PreferencesProto.PreferenceMap.parseFrom(it).getPreferencesOrThrow("local_base_model_file_path").string
            }
            val path = if (layaCase) InstrumentationRegistry.getArguments().getString("layaReplyModel")
                ?: configuredPath else configuredPath
            val modelFile = File(path)
            assertTrue("The selected NPU model must be readable.", modelFile.isFile && modelFile.canRead() && modelFile.length() > 0)
            val modelLength = modelFile.length()
            val modelModified = modelFile.lastModified()
            report.put("model_name", modelFile.name).put("model_override", path != configuredPath)
                .put("npu_requested_max_output_tokens", RemoteControlPlannerPolicy.NPU_REQUESTED_MAX_OUTPUT_TOKENS)
            val store = InfraredRemoteStore(context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
            val stateStore = ToshibaAcStateStore(context)
            val auxiliaryStore = ToshibaAcAuxStateStore(context)
            val capabilityReader = PhoneInfraredSender(context)
            val coordinator = RemoteControlCoordinator()
            val lightingDevice = if (layaCase) store.load().filter { it.category == "照明" }.single() else null
            val fullOn = lightingDevice?.actions?.single {
                identifyPanasonicLightingPreset(it.signal)?.operation == PanasonicLightingOperation.FULL_ON
            }
            val loadDevices = { if (lightingDevice == null) store.load() else store.load().filter { it.id == lightingDevice.id } }
            val apiFactory: (() -> Boolean) -> RemoteControlApi = { active -> RemoteControlApi(RemoteControlPorts(
                loadDevices = loadDevices, capabilities = {
                    check(!useRemoRoute) { "Remo must not inspect phone capabilities" }
                    capabilityReader.capabilities()
                },
                transmit = { signal ->
                    check(!useRemoRoute)
                    if (layaCase) {
                        check(acknowledgments.get() == 1)
                        val preset = identifyPanasonicLightingPreset(signal)
                        check(preset != null && preset == identifyPanasonicLightingPreset(requireNotNull(fullOn).signal))
                        check(attempts.incrementAndGet() == 1)
                        events += "send_started"
                        if (physical) capabilityReader.send(signal)
                        events += "send_completed"
                    }
                    sent += signal.copy(data = signal.data.toList())
                },
                loadAcState = stateStore::get,
                saveAcState = { _, _ -> stateWrites.incrementAndGet(); error("Read-only inline planner: state writes are forbidden") },
                loadAcAuxState = auxiliaryStore::get,
                saveAcAuxState = { _, _ -> stateWrites.incrementAndGet(); error("Read-only inline planner: auxiliary writes are forbidden") },
                isRequestValid = active,
                transmitSnapshot = { outputSnapshot },
                transmitRouted = if (!useRemoRoute) null else { route, signal ->
                    check(route == outputSnapshot)
                    sent += signal.copy(data = signal.data.toList())
                }), coordinator) }
            val messages = InlineRemoteControlMessagePorts(
                insertUser = { chatId, text -> rows += Message(messageID = rowIds.incrementAndGet(), chatId = chatId, message = text, isSendbyMe = true) },
                insertAssistant = { chatId, text, source -> rowIds.incrementAndGet().also { id ->
                    val shown = if (layaCase) {
                        val started = SystemClock.elapsedRealtime()
                        val response = RemoteControlChatModelLease.run {
                            generateRemoteControlNpuPlan(context, path, """
                                照明の全灯リクエストを受け付けました。これから対象と操作を確認します。
                                まだ操作していません。次のうち自然な受付文を1つ選び、候補番号だけを返してください。
                                0: 照明を全灯にする依頼を受け付けました。機器と操作を確認します。
                                1: 照明の全灯ですね。機器と操作を確認します。
                                2: 承知しました。照明と全灯の操作を確認します。
                            """.trimIndent())
                        }
                        val index = parseRemoteControlReplyIndex(response)
                        report.put("acknowledgment_elapsed_ms", SystemClock.elapsedRealtime() - started)
                        report.put("acknowledgment_model_output", response).put("acknowledgment_index", index ?: JSONObject.NULL)
                        val acknowledgment = ACKNOWLEDGMENTS[requireNotNull(index) { "Invalid LLM acknowledgment selection" }]
                        acknowledgments.incrementAndGet()
                        events += "llm_acknowledgment"
                        report.put("acknowledgment", acknowledgment)
                        acknowledgment
                    } else text
                    rows += Message(messageID = id, chatId = chatId, message = shown, isSendbyMe = false, localSourceSummary = source)
                } },
                updateAssistant = { id, text, source ->
                    val index = rows.indexOfFirst { it.messageID == id }
                    check(index >= 0)
                    updates.getOrPut(id) { AtomicInteger() }.incrementAndGet()
                    rows[index] = rows[index].copy(message = text, localSourceSummary = source)
                },
            )
            RemoteControlChatModelLease.run {
                withContext(Dispatchers.IO) { NpuKotlinConversationProductRoute.reset("inline-registered-real-test-start") }
            }
            report.put("stage", "real_inference")
            withTimeout(210_000) {
                val scenarios = if (layaCase) listOf(LAYA_LIGHTING_REQUEST to PanasonicLightingOperation.FULL_ON)
                else listOf(LAYA_LIGHTING_REQUEST to PanasonicLightingOperation.FULL_ON,
                    "ラミィ、照明を消灯にして" to PanasonicLightingOperation.OFF,
                    "照明を普段にして" to PanasonicLightingOperation.PREFERRED_ON)
                for ((command, expected) in scenarios) {
                    val roundRecords = JSONArray()
                    val replyRecords = JSONArray()
                    val record = JSONObject().put("command", command).put("expected_operation", expected.name)
                        .put("model_rounds", roundRecords).put("reply_rounds", replyRecords).put("passed", false)
                    records.put(record)
                    val policy = RemoteControlConversationPolicy()
                    val current = InlineRemoteControlConversation(scope, apiFactory, newModel = {
                        modelFactories.incrementAndGet()
                        object : RemoteControlChatModel {
                            override suspend fun generate(prompt: String): String {
                                modelCalls.incrementAndGet()
                                val round = JSONObject().put("round", roundRecords.length() + 1)
                                    .put("prompt_chars", prompt.length).put("history_results", safeHistoryResults(prompt))
                                roundRecords.put(round)
                                val started = SystemClock.elapsedRealtime()
                                try {
                                    return generateRemoteControlNpuPlan(context, path, prompt).also {
                                        // Only this dedicated catalog's public meaning/scoped IDs were prompted.
                                        round.put("response", it).put("response_length", it.length)
                                    }
                                } finally { round.put("elapsed_ms", SystemClock.elapsedRealtime() - started) }
                            }
                            override suspend fun generateReply(prompt: String): String {
                                replyCalls.incrementAndGet()
                                if (layaCase) events += "llm_result_report"
                                val started = SystemClock.elapsedRealtime()
                                val reply = JSONObject().put("fake_ir_count_before_reply", sent.size)
                                replyRecords.put(reply)
                                return generateRemoteControlNpuPlan(context, path, prompt).also { response ->
                                    reply.put("response", response).put("elapsed_ms", SystemClock.elapsedRealtime() - started)
                                    reply.put("valid_selection", parseRemoteControlReplyIndex(response) != null)
                                }
                            }
                            override suspend fun finishSession() {
                                try { NpuKotlinConversationProductRoute.reset("inline-registered-real-test-finished") }
                                finally { finishes.incrementAndGet() }
                            }
                        }
                    }, messages = messages, policy = policy, isForeground = { true }, isChatCurrent = { it == CHAT_ID })
                    controller = current
                    val catalog = withContext(Dispatchers.IO) { apiFactory { false }.catalog() }
                    assertTrue("The real registered catalog must be readable.", catalog.ok)
                    val route = policy.route(command, catalog.devices, nowMs = System.currentTimeMillis())
                    record.put("route", if (route is RemoteControlConversationRoute.Operation) "operation" else "other")
                    assertTrue("The current user instruction must use the production operation route.", route is RemoteControlConversationRoute.Operation)
                    val beforeRows = rows.size
                    val beforeSent = sent.size
                    val beforeFinishes = finishes.get()
                    assertTrue(current.submit(route, command, CHAT_ID))
                    awaitIdle(current)
                    val addedRows = rows.drop(beforeRows)
                    val assistant = addedRows.singleOrNull { !it.isSendbyMe }
                    val metadata = assistant?.remoteControlCardMetadata()
                    record.put("new_user_rows", addedRows.count { it.isSendbyMe })
                        .put("new_assistant_rows", addedRows.count { !it.isSendbyMe })
                        .put("assistant_update_count", assistant?.let { updates[it.messageID]?.get() } ?: 0)
                        .put("busy_complete", !current.state.value.busy)
                        .put("status", metadata?.status ?: JSONObject.NULL).put("phase", metadata?.phase?.name ?: JSONObject.NULL)
                        .put("write_attempted", metadata?.writeAttempted ?: false).put("emitted", metadata?.emitted ?: false)
                        .put("message", assistant?.message ?: JSONObject.NULL)
                        .put("fake_ir_count", sent.size - beforeSent)
                        .put("fake_operation", if (sent.size > beforeSent) identifyPanasonicLightingPreset(sent.last())?.operation?.name ?: JSONObject.NULL else JSONObject.NULL)
                    assertEquals("A command must append one user row and one assistant card.", 2, addedRows.size)
                    assertEquals(1, addedRows.count { it.isSendbyMe })
                    assertNotNull("A command must own an assistant card.", assistant)
                    assertEquals(1, updates[assistant!!.messageID]?.get())
                    assertTrue(assistant.isRemoteControlCard())
                    assertEquals("送信処理済み（受信未確認）", metadata?.status)
                    assertEquals(InlineRemoteControlPhase.COMPLETED, metadata?.phase)
                    assertEquals(beforeSent + 1, sent.size)
                    assertEquals(expected, identifyPanasonicLightingPreset(sent.last())?.operation)
                    assertEquals(beforeFinishes + 1, finishes.get())
                    assertEquals("One read-only reply follows the only transmit.", 1, replyRecords.length())
                    assertTrue("The real model must select a valid app-authored reply.", replyRecords.getJSONObject(0).getBoolean("valid_selection"))
                    assertEquals(beforeSent + 1, replyRecords.getJSONObject(0).getInt("fake_ir_count_before_reply"))
                    assertTrue(assistant.message.contains("信号を"))
                    assertTrue(assistant.message.endsWith("送りました。"))
                    assertFalse(assistant.message.contains("消灯しました。"))
                    assertFalse(current.state.value.busy || current.state.value.active)
                    record.put("passed", true).put("same_assistant_row_updated", true)

                    if (expected == PanasonicLightingOperation.FULL_ON) {
                        for (text in listOf("照明を消しての意味を説明して", "「照明を消して」を翻訳して", "照明を消さないで")) {
                            val callsBefore = modelCalls.get()
                            val factoriesBefore = modelFactories.get()
                            val sendsBefore = sent.size
                            val rowsBefore = rows.size
                            val excludedRoute = policy.route(text, catalog.devices, nowMs = System.currentTimeMillis())
                            assertTrue(excludedRoute is RemoteControlConversationRoute.Chat)
                            assertFalse(current.submit(excludedRoute, text, CHAT_ID))
                            assertEquals(callsBefore, modelCalls.get())
                            assertEquals(factoriesBefore, modelFactories.get())
                            assertEquals(sendsBefore, sent.size)
                            assertEquals(rowsBefore, rows.size)
                            excluded.put(JSONObject().put("text", text).put("route", "chat")
                                .put("model_calls", 0).put("fake_ir_count", 0).put("inline_rows", 0))
                        }
                    }
                    current.close()
                    controller = null
                }
            }
            assertEquals(if (layaCase) 1 else 3, sent.size)
            assertEquals(if (layaCase) 1 else 3, replyCalls.get())
            if (layaCase) assertEquals(
                listOf("llm_acknowledgment", "send_started", "send_completed", "llm_result_report"), events.toList(),
            )
            assertEquals(0, stateWrites.get())
            assertEquals(modelLength, modelFile.length())
            assertEquals(modelModified, modelFile.lastModified())
            report.put("passed", true).put("stage", "complete")
        } finally {
            controller?.close()
            withContext(NonCancellable) {
                try {
                    controller?.let { withTimeout(60_000) { awaitIdle(it) } }
                } finally {
                    scope.cancel()
                    val after = preferenceFiles(context)
                    val unchanged = before == after
                    report.put("preferences_after", snapshotSummary(after)).put("preferences_unchanged", unchanged)
                        .put("fake_ir_count", sent.size).put("state_write_attempts", stateWrites.get())
                        .put("model_calls", modelCalls.get()).put("reply_model_calls", replyCalls.get()).put("model_sessions_finished", finishes.get())
                        .put("memory_user_rows", rows.count { it.isSendbyMe }).put("memory_assistant_rows", rows.count { !it.isSendbyMe })
                    if (layaCase) report.put("events", JSONArray(events.toList()))
                        .put("physical_ir_attempts", if (physical) attempts.get() else 0)
                        .put("physical_ir_completed", physical && sent.isNotEmpty())
                        .put("appliance_reception_confirmed", false)
                    if (!unchanged) report.put("passed", false).put("stage", "preservation_failed")
                    assertTrue("Read-only inline reproduction changed preferences; nothing is restored automatically.", unchanged)
                }
            }
        }
    }

    private suspend fun awaitIdle(controller: InlineRemoteControlConversation) {
        while (controller.state.value.busy) delay(20)
    }

    private fun safeHistoryResults(prompt: String): JSONArray {
        val marker = "今回の読み取り履歴（実測状態・接続鍵・原波形は含みません）: "
        val offset = prompt.indexOf(marker)
        require(offset >= 0)
        val value = JSONTokener(prompt.substring(offset + marker.length)).nextValue()
        require(value is JSONArray && value.length() <= 2)
        return JSONArray(List(value.length()) { safeHistoryValue(value.getJSONObject(it).getJSONObject("result")) })
    }

    private fun safeHistoryValue(value: Any?): Any = when (value) {
        is JSONObject -> JSONObject().also { result -> value.keys().asSequence().filter { it in HISTORY_KEYS }.forEach { result.put(it, safeHistoryValue(value.get(it))) } }
        is JSONArray -> JSONArray(List(value.length()) { safeHistoryValue(value.get(it)) })
        is String -> value.take(500)
        is Number, is Boolean -> value
        else -> JSONObject.NULL
    }

    private fun preferenceFiles(context: Context): Map<String, String> = buildMap {
        listOf("shared_prefs" to File(context.applicationInfo.dataDir, "shared_prefs"), "datastore" to File(context.filesDir, "datastore"))
            .forEach { (kind, directory) -> directory.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }.forEach {
                put("$kind/${it.name}", sha256(it.readBytes()))
            } }
    }

    private fun snapshotSummary(snapshot: Map<String, String>): JSONObject = JSONObject().apply {
        listOf("shared_prefs", "datastore").forEach { kind ->
            val selected = snapshot.filterKeys { it.startsWith("$kind/") }.toSortedMap()
            put("${kind}_sha256", sha256(selected.entries.joinToString("\n") { "${it.key}:${it.value}" }.toByteArray(Charsets.UTF_8)))
            put("${kind}_file_count", selected.size)
        }
        put("settings_pb_sha256", snapshot["datastore/ollama_settings.preferences_pb"] ?: JSONObject.NULL)
        put("infrared_preferences_sha256", snapshot["shared_prefs/${InfraredRemoteStore.PREFERENCES_NAME}.xml"] ?: JSONObject.NULL)
        put("ac_state_preferences_sha256", snapshot["shared_prefs/${ToshibaAcStateStore.PREFERENCES_NAME}.xml"] ?: JSONObject.NULL)
        put("ac_aux_preferences_sha256", snapshot["shared_prefs/${ToshibaAcAuxStateStore.PREFERENCES_NAME}.xml"] ?: JSONObject.NULL)
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private companion object {
        const val CHAT_ID = 70_001
        const val LAYA_LIGHTING_REQUEST = "ラミィ、照明を全灯にして"
        val ACKNOWLEDGMENTS = listOf(
            "照明を全灯にする依頼を受け付けました。機器と操作を確認します。",
            "照明の全灯ですね。機器と操作を確認します。",
            "承知しました。照明と全灯の操作を確認します。",
        )
        val HISTORY_KEYS = setOf("total", "query_matched", "query_notice", "devices", "device_id", "name", "category",
            "supports_ac_state", "device_revision", "operations", "operation_id", "display_name", "can_send", "reason",
            "kind", "meaning", "ac_capabilities", "min_temperature_c", "max_temperature_c", "temperature_step_c", "modes",
            "fans", "forced_auto_fan_modes", "fan_mode_has_no_temperature", "request_target_device_id", "registered_action_count", "sendable_action_count")
    }
}
