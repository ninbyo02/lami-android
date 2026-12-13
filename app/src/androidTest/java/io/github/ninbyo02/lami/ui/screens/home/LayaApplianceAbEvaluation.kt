package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import io.github.ninbyo02.lami.infrared.*
import io.github.ninbyo02.lami.laya.LayaDecision
import io.github.ninbyo02.lami.laya.LayaTrialMode
import io.github.ninbyo02.remotest.RemoSignal
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

/** Offline evaluation only. All catalogs, permissions, receipts and transmissions are in memory. */
class LayaApplianceAbEvaluation(private val context: Context, private val root: File, private val environment: String) {
    suspend fun evaluate() {
        val cases = File(root, "cases.jsonl").readLines().filter(String::isNotBlank).map(::JSONObject)
        check(cases.isNotEmpty())
        val predictionsFile = File(root, "quantized-predictions.json")
        val predictions = if (predictionsFile.exists()) JSONObject(predictionsFile.readText()) else null
        val rows = JSONArray()
        // Exercise the same code before collecting timings; this is not a model warm-up.
        repeat(12) { execute(cases.first(), false, null) }
        for (case in cases) {
            val direct = execute(case, false, predictions)
            val candidate = execute(case, true, predictions)
            rows.put(JSONObject().put("case", case).put("direct", direct).put("laya", candidate))
        }
        val output = JSONObject().put("environment", environment)
            .put("real_model_results", predictions != null).put("timing_excludes_model_inference", true)
            .put("classifier_source", if (predictions == null) "probe_always_allows" else "replayed_QAIRT_PC_simulator_predictions").put("physical_ir", false).put("physical_http", false)
            .put("generative_model_disabled", true).put("permission", "DAILY")
            .put("initial_ac_state", "ON / COOL / 26.0 C / AUTO fan")
            .put("rows", rows)
        File(root, if (predictions == null) "direct-probe.json" else "paired-results.json").writeText(output.toString(2))
        check(rows.length() == cases.size)
        println("Laya appliance A/B: ${rows.length()} paired requests; real predictions=${predictions != null}")
    }

    private suspend fun execute(case: JSONObject, gated: Boolean, predictions: JSONObject?): JSONObject {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sent = CopyOnWriteArrayList<RemoSignal>()
        val receipts = CopyOnWriteArrayList<String>()
        val classifierTexts = CopyOnWriteArrayList<String>()
        var classification: String? = null
        var requiresModel = false
        val initial = ToshibaAcState(power = true)
        var ac = ToshibaAcSavedState(initial, initial)
        val signals = mutableMapOf<RemoSignal, Pair<String, String>>()
        val lights = PanasonicLightingOperation.entries.filter { it !in setOf(PanasonicLightingOperation.CHANNEL_CONFIRM, PanasonicLightingOperation.SLEEP_30) }
        val devices = listOf(
            IrRemoteDevice("ac", "エアコン", "エアコン", emptyList(), RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id),
            IrRemoteDevice("tv", "テレビ", "テレビ", SonyTvOperation.entries.map { operation ->
                val signal = sonyTvSignal(operation); signals[signal] = "tv" to operation.name
                IrRemoteAction("tv-${operation.name}", operation.displayName, signal, IrPlaybackMode.ORIGINAL,
                    signalSource = IrSignalSource.SONY_TV_COMPATIBLE)
            }, RemoteModel.SONY_RMF_TX400J.id),
            IrRemoteDevice("light", "照明", "照明", lights.map { operation ->
                val signal = panasonicLightingSignal(operation, 1, 38); signals[signal] = "light" to operation.name
                IrRemoteAction("light-${operation.name}", operation.label, signal, IrPlaybackMode.ORIGINAL,
                    signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
            }, RemoteModel.PANASONIC_HK9488.id),
        )
        val coordinator = RemoteControlCoordinator()
        val api: (() -> Boolean) -> RemoteControlApi = { current -> RemoteControlApi(RemoteControlPorts(
            loadDevices = { devices }, capabilities = { PhoneIrCapabilities(true, listOf(38_000..40_000)) },
            transmit = { sent += it }, loadAcState = { ac }, saveAcState = { _, value -> ac = value },
            loadAcAuxState = { ToshibaAcAuxSavedState() }, saveAcAuxState = { _, _ -> error("No auxiliary writes") },
            isRequestValid = current,
        ), coordinator) }
        val policy = RemoteControlConversationPolicy()
        val conversation = InlineRemoteControlConversation(scope, api, {
            requiresModel = true
            error("A generative planner is outside this typed-operation comparison")
        }, InlineRemoteControlMessagePorts(
            insertUser = { _, _ -> }, insertAssistant = { _, text, _ -> receipts += text; 1 },
            updateAssistant = { _, text, _ -> receipts += text },
        ), policy = policy, isChatCurrent = { it == 1 },
            permissions = RemoteChatPermissions({ _, _ -> RemoteChatPermissionMode.DAILY }, { _, _ -> error("No permission writes") }))
        val laya = LayaHomeTrial(context, scope, conversation,
            LayaHomeTrialBindings(if (gated) LayaTrialMode.LIGHTING else LayaTrialMode.OFF,
                classify = { text ->
                    classifierTexts += text
                    classification = if (predictions == null) "DEVICE_ACTION" else predictions.getJSONObject(text).getString("prediction")
                    LayaDecision.valueOf(checkNotNull(classification))
                }, transmitSnapshot = { InfraredTransmitSnapshot() }), { error("No reply model") })
        val bridge = LiveConversationRemoteControl()
        val confirmationRequired = AtomicBoolean()
        val observer = scope.launch {
            conversation.state.first { it.remoteConfirmation != null || it.sparkConfirmation != null }
            confirmationRequired.set(true)
            bridge.cancel()
        }
        val catalog = api { false }.catalog().devices
        val text = case.getString("text")
        val start = System.nanoTime()
        val route = policy.routeLiveRemoteControl(text, catalog, 1_000)
        var error: String? = null
        try {
            if (route !is RemoteControlConversationRoute.Chat && route !is RemoteControlConversationRoute.ScheduleLightingOff) {
                withTimeout(3_000) { bridge.run(conversation, route, text, 1, { true },
                    operationBlockReason = { laya.liveOperationBlockReason(route, catalog) }, reply = receipts::add) }
            }
        } catch (failure: Exception) { error = failure.javaClass.simpleName + ": " + failure.message }
        val ms = (System.nanoTime() - start) / 1_000_000.0
        val effects = JSONArray()
        sent.forEach { signal ->
            val named = signals[signal]
            effects.put(if (named != null) JSONObject().put("kind", named.first).put("operation", named.second)
                else JSONObject().put("kind", "ac").put("power", ac.desired.power).put("mode", ac.desired.mode.name)
                    .put("temperatureC", ac.desired.temperatureC).put("fan", ac.desired.fan.name))
        }
        val expected = case.optJSONObject("expected_effect")
        val effectMatches = expected != null && sent.size == case.getInt("expected_sends") &&
            (0 until effects.length()).all { index -> expected.keys().asSequence().all { key ->
                val actual = effects.getJSONObject(index).opt(key)
                val want = expected.get(key)
                if (actual is Number && want is Number) actual.toDouble() == want.toDouble() else actual == want
            } }
        val result = JSONObject().put("elapsed_ms", ms).put("route", route.javaClass.simpleName)
            .put("sends", sent.size).put("effects", effects).put("correct_execution", effectMatches)
            .put("classifier_texts", JSONArray(classifierTexts)).put("classifier_decision", classification ?: JSONObject.NULL)
            .put("requires_generative_model", requiresModel).put("reply", receipts.lastOrNull() ?: JSONObject.NULL)
            .put("requires_confirmation", confirmationRequired.get())
            .put("error", error ?: JSONObject.NULL)
        observer.cancel(); bridge.cancel(); conversation.close(); laya.cancelObservation(); scope.cancel()
        return result
    }
}
