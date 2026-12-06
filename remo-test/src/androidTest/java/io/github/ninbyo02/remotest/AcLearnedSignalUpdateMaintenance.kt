package io.github.ninbyo02.remotest

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import io.github.ninbyo02.lami.infrared.AcLearningMode
import io.github.ninbyo02.lami.infrared.AcSettingLearningJson
import io.github.ninbyo02.lami.infrared.AcSettingLearningStore
import io.github.ninbyo02.lami.infrared.InfraredRemoteJson
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.ToshibaAcAuxStateStore
import io.github.ninbyo02.lami.infrared.ToshibaAcStateStore
import io.github.ninbyo02.lami.infrared.acLearningRawFingerprint
import io.github.ninbyo02.lami.infrared.phonePlaybackSignal
import io.github.ninbyo02.lami.infrared.toshibaAcSwingCaptureProblem
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Explicit LAMI-only repair of one or two existing, unbound learned actions from reviewed
 * accepted collection captures (or explicitly allowed matching confirmed history). IDs, names,
 * order, binding, state and source documents stay
 * unchanged. This does not identify commands: the caller must review their contents first.
 * Only capabilities are read; no network client, transmit call, microphone or TV is used.
 *
 * dryRun=true reviews a plan. confirmUpdate=true additionally requires its three hashes.
 * allowMatchingConfirmedHistory=true never confirms a draft or modifies its acceptance map.
 * Preference snapshots provide optimistic conflict detection, not a global transaction.
 */
class AcLearnedSignalUpdateMaintenance : Instrumentation() {
    private var request = Bundle()

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        request = arguments?.let(::Bundle) ?: Bundle()
        start()
    }

    override fun onStart() {
        val result = Bundle().apply {
            putBoolean("updated", false)
            putBoolean("saved", false)
            putInt("save_attempts", 0)
            putBoolean("infrared_emitted", false)
        }
        try {
            val target = targetContext.applicationContext ?: targetContext
            require(target.packageName == TARGET_PACKAGE) { "This operation may target only LAMI." }
            val dryRun = strictFlag("dryRun")
            val confirmed = strictFlag("confirmUpdate")
            require(dryRun.xor(confirmed)) { "Specify exactly one of dryRun=true or confirmUpdate=true." }
            val allowMatchingConfirmedHistory = strictFlag("allowMatchingConfirmedHistory")
            result.putBoolean("allow_matching_confirmed_history", allowMatchingConfirmedHistory)
            val deviceId = requiredString("deviceId")
            val requested = parseUpdates(requiredString("updatesJson"))
            val ir = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val collections = target.getSharedPreferences(AcSettingLearningStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val states = target.getSharedPreferences(ToshibaAcStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val auxiliary = target.getSharedPreferences(ToshibaAcAuxStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val store = InfraredRemoteStore(ir)
            synchronized(ir) {
                synchronized(collections) {
                    val before = store.load()
                    val irRaw = requireNotNull(ir.getString(InfraredRemoteStore.STORAGE_KEY, null)) { "The IR document is missing." }
                    val irBefore = snapshot(ir)
                    val collectionRaw = requireNotNull(collections.getString(AcSettingLearningStore.STORAGE_KEY, null)) { "The source collection is missing." }
                    val collectionBefore = snapshot(collections)
                    val stateBefore = snapshot(states)
                    val auxiliaryBefore = snapshot(auxiliary)
                    val sessions = AcSettingLearningJson.decode(collectionRaw)
                    val device = requireNotNull(before.singleOrNull { it.id == deviceId }) { "The requested device does not exist uniquely." }
                    require(device.category == "エアコン" && device.remoteModelId == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id) {
                        "The target must be the registered Toshiba AC profile."
                    }
                    val capabilities = PhoneInfraredSender(target).capabilities()
                    val changes = JSONArray()
                    val replacements = requested.associate { update ->
                        val old = requireNotNull(device.actions.singleOrNull { it.id == update.actionId }) { "The requested action does not exist uniquely in this device." }
                        require(old.signalSource == IrSignalSource.LEARNED) { "Only existing learned actions can be updated." }
                        require(old.id != device.acSwingActionId) { "The currently bound swing action is protected." }
                        val session = requireNotNull(sessions.singleOrNull { it.id == update.sessionId }) { "The requested source session does not exist uniquely." }
                        require(session.deviceId == device.id && session.remoteModelId == device.remoteModelId &&
                            session.mode in listOf(AcLearningMode.SWING, AcLearningMode.TEMPERATURE)) {
                            "The source must be this device/profile's swing or temperature collection."
                        }
                        val capture = requireNotNull(session.captures.singleOrNull { it.id == update.captureId }) { "The requested source capture does not exist uniquely." }
                        require(capture.confirmed && capture.quality.canConfirm) {
                            "The source must be a confirmed, valid capture. An unconfirmed draft cannot be used."
                        }
                        val latestCapture = requireNotNull(session.captureForStep(capture.stepId)) { "The source step has no latest capture." }
                        val accepted = capture.id in session.acceptedCaptureIds.values &&
                            session.acceptedCaptureForStep(capture.stepId)?.id == capture.id
                        val usedMatchingConfirmedHistory = !accepted && allowMatchingConfirmedHistory &&
                            latestCapture.quality.canConfirm && latestCapture.signal == capture.signal &&
                            latestCapture.receivedAtEpochMillis >= capture.receivedAtEpochMillis
                        require(accepted || usedMatchingConfirmedHistory) {
                            "The source must be currently accepted, or explicit matching confirmed history with an identical valid latest capture."
                        }
                        val replacement = old.copy(
                            signal = capture.signal.copy(data = capture.signal.data.toList()),
                            playbackMode = IrPlaybackMode.ORIGINAL,
                            transmitFrequencyKhz = null,
                            signalSource = IrSignalSource.LEARNED,
                        )
                        require(toshibaAcSwingCaptureProblem(replacement) == null) { "The source has an invalid long infrared ON interval." }
                        require(phonePlaybackSignal(replacement, capabilities) == capture.signal) { "Phone playback would change the source waveform." }
                        require(old == replacement || toshibaAcSwingCaptureProblem(old) != null) {
                            "Only an invalid long-ON learned action or an already identical result may be updated."
                        }
                        changes.put(JSONObject()
                            .put("action_id", old.id).put("action_name", old.name)
                            .put("session_id", session.id).put("session_revision", session.revision)
                            .put("capture_id", capture.id).put("step_id", capture.stepId)
                            .put("latest_capture_id", latestCapture.id)
                            .put("used_matching_confirmed_history", usedMatchingConfirmedHistory)
                            .put("source_mode", session.mode.name).put("changed", old != replacement)
                            .put("old_frequency_khz", old.signal.freq).put("new_frequency_khz", replacement.signal.freq)
                            .put("old_pulse_count", old.signal.data.size).put("new_pulse_count", replacement.signal.data.size)
                            .put("old_signal_sha256", acLearningRawFingerprint(old.signal))
                            .put("new_signal_sha256", acLearningRawFingerprint(replacement.signal)))
                        old.id to replacement
                    }
                    val updatedDevice = device.copy(actions = device.actions.map { replacements[it.id] ?: it })
                    val updated = before.map { if (it.id == device.id) updatedDevice else it }
                    val encodedBefore = InfraredRemoteJson.encode(before)
                    val plannedRaw = InfraredRemoteJson.encode(updated)
                    val irHash = sha256(encodedBefore)
                    val collectionHash = sha256(collectionRaw)
                    val planHash = sha256(plannedRaw)
                    val changedCount = device.actions.count { replacements[it.id]?.let { next -> next != it } == true }
                    result.putString("ir_sha256", irHash)
                    result.putString("collection_sha256", collectionHash)
                    result.putString("plan_sha256", planHash)
                    result.putString("updates_json", changes.toString())
                    result.putInt("changed_count", changedCount)
                    checkExpectedHash("expectedIrSha256", irHash, required = !dryRun)
                    checkExpectedHash("expectedCollectionSha256", collectionHash, required = !dryRun)
                    checkExpectedHash("expectedPlanSha256", planHash, required = !dryRun)
                    require(updatedDevice.copy(actions = device.actions) == device &&
                        updatedDevice.actions.map { it.id } == device.actions.map { it.id } &&
                        device.actions.all { old ->
                            val next = updatedDevice.actions.single { it.id == old.id }
                            if (old.id in replacements) next.copy(signal = old.signal, playbackMode = old.playbackMode,
                                transmitFrequencyKhz = old.transmitFrequencyKhz, signalSource = old.signalSource) == old else next == old
                        } && before.filterNot { it.id == device.id } == updated.filterNot { it.id == device.id }) {
                        "The plan changes data outside the requested action signal fields."
                    }
                    require(store.load() == before && ir.getString(InfraredRemoteStore.STORAGE_KEY, null) == irRaw && snapshot(ir) == irBefore) {
                        "IR preferences changed while preparing the update; nothing was saved."
                    }
                    require(collections.getString(AcSettingLearningStore.STORAGE_KEY, null) == collectionRaw &&
                        snapshot(collections) == collectionBefore && snapshot(states) == stateBefore && snapshot(auxiliary) == auxiliaryBefore) {
                        "Collections or AC settings changed while preparing the update; nothing was saved."
                    }
                    if (!dryRun && changedCount != 0) {
                        result.putInt("save_attempts", 1)
                        try {
                            store.save(updated)
                            result.putBoolean("saved", true)
                        } catch (error: Throwable) {
                            // A failed commit can still alter SharedPreferences' in-memory map.
                            // Restore only our one key, and only while it still equals our plan.
                            if (ir.getString(InfraredRemoteStore.STORAGE_KEY, null) == plannedRaw) {
                                result.putBoolean("restore_attempted", true)
                                try {
                                    check(ir.edit().putString(InfraredRemoteStore.STORAGE_KEY, irRaw).commit()) { "The prior IR document could not be restored." }
                                    result.putBoolean("prior_raw_restored", true)
                                } catch (restoreError: Throwable) {
                                    result.putBoolean("prior_raw_restored", false)
                                    result.putString("restore_error", "${restoreError.javaClass.simpleName}: ${restoreError.message.orEmpty()}")
                                    error.addSuppressed(restoreError)
                                }
                            }
                            throw error
                        }
                    }
                    val actual = store.load()
                    require(actual == if (dryRun) before else updated) { "Saved data differs from the reviewed update." }
                    require(snapshot(ir) - InfraredRemoteStore.STORAGE_KEY == irBefore - InfraredRemoteStore.STORAGE_KEY &&
                        snapshot(collections) == collectionBefore && snapshot(states) == stateBefore && snapshot(auxiliary) == auxiliaryBefore) {
                        "Other preferences, source collections or AC state changed unexpectedly."
                    }
                    if (dryRun || changedCount == 0) require(ir.getString(InfraredRemoteStore.STORAGE_KEY, null) == irRaw) {
                        "A read-only or identical plan changed the stored IR document."
                    }
                    result.putBoolean("updated", !dryRun)
                    result.putBoolean("dry_run", dryRun)
                    result.putString("target_package", target.packageName)
                    result.putString("device_id", device.id)
                    result.putInt("requested_count", requested.size)
                    result.putInt("saved_changed_count", if (dryRun) 0 else changedCount)
                    result.putString("actual_after_sha256", sha256(InfraredRemoteJson.encode(actual)))
                    result.putBoolean("other_actions_preserved", true)
                    result.putBoolean("other_devices_preserved", true)
                    result.putBoolean("binding_preserved", true)
                    result.putBoolean("other_preferences_preserved", true)
                    result.putBoolean("source_collection_preserved", true)
                    result.putBoolean("state_preferences_preserved", true)
                    result.putString("stream", "\n${if (dryRun) "Dry run" else "Confirmed update"}: $changedCount of ${requested.size} existing learned actions ${if (dryRun) "would change" else "changed"}. No infrared emitted.\n")
                }
            }
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("error", "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            result.putString("stream", "\nLearned signal update stopped: ${error.message.orEmpty()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private data class Update(val actionId: String, val sessionId: String, val captureId: String)

    private fun parseUpdates(json: String): List<Update> {
        require(json.toByteArray(Charsets.UTF_8).size <= 4_096) { "updatesJson is too large." }
        val tokenizer = JSONTokener(json)
        val array = tokenizer.nextValue()
        require(array is JSONArray && tokenizer.nextClean() == '\u0000' && array.length() in 1..2) { "updatesJson must be one array of one or two updates." }
        return List(array.length()) { index ->
            val item = array.get(index)
            require(item is JSONObject && item.keys().asSequence().toSet() == setOf("actionId", "sessionId", "captureId")) { "Each update must contain only actionId, sessionId and captureId." }
            fun string(key: String): String = (item.get(key) as? String)?.also {
                require(it.isNotBlank()) { "$key must not be blank." }
            } ?: error("$key must be a string.")
            Update(string("actionId"), string("sessionId"), string("captureId"))
        }.also { require(it.map(Update::actionId).toSet().size == it.size) { "Each actionId may be specified only once." } }
    }

    private fun snapshot(preferences: SharedPreferences): Map<String, Any?> = preferences.all.mapValues { (_, value) ->
        if (value is Set<*>) value.toSet() else value
    }
    private fun strictFlag(key: String): Boolean = request.getString(key)?.toBooleanStrictOrNull()
        ?: if (!request.containsKey(key)) false else error("$key must be true or false.")
    private fun requiredString(key: String): String = request.getString(key)?.also { require(it.isNotBlank()) { "$key must not be blank." } }
        ?: error("$key is required.")
    private fun checkExpectedHash(key: String, actual: String, required: Boolean) {
        if (!request.containsKey(key)) { require(!required) { "$key is required; repeat dry run." }; return }
        val expected = request.getString(key)
        require(expected != null && expected.matches(Regex("[a-f0-9]{64}")) && expected == actual) { "$key differs from the reviewed data; repeat dry run." }
    }
    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private companion object { const val TARGET_PACKAGE = "io.github.ninbyo02.lami" }
}
