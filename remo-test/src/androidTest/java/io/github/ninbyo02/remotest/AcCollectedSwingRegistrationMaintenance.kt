package io.github.ninbyo02.remotest

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import io.github.ninbyo02.lami.infrared.AcLearningMode
import io.github.ninbyo02.lami.infrared.AcSettingLearningJson
import io.github.ninbyo02.lami.infrared.AcSettingLearningStore
import io.github.ninbyo02.lami.infrared.InfraredRemoteJson
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.acLearningRawFingerprint
import io.github.ninbyo02.lami.infrared.phonePlaybackSignal
import io.github.ninbyo02.lami.infrared.planAcCollectedSwingRegistration
import java.security.MessageDigest

/**
 * Explicit LAMI-only collection-to-action registration. Reads the completed collection and
 * hardware capabilities, then optionally appends and binds one exact learned action. No
 * waveform generation, repair, network, IR sender, TV, microphone, or collection write occurs.
 */
class AcCollectedSwingRegistrationMaintenance : Instrumentation() {
    private var request = Bundle()

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        request = arguments?.let(::Bundle) ?: Bundle()
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            val target = targetContext.applicationContext ?: targetContext
            require(target.packageName == TARGET_PACKAGE) { "This operation may target only LAMI." }
            val dryRun = strictFlag("dryRun")
            val confirmed = strictFlag("confirmRegistration")
            require(dryRun.xor(confirmed)) { "Specify exactly one of dryRun=true or confirmRegistration=true." }
            val deviceId = requiredString("deviceId")
            val sessionId = requiredString("sessionId")
            val captureId = requiredString("representativeCaptureId")
            val irPreferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val collectionPreferences = target.getSharedPreferences(AcSettingLearningStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val store = InfraredRemoteStore(irPreferences)
            synchronized(irPreferences) {
                synchronized(collectionPreferences) {
                    val before = store.load()
                    val irRawBefore = irPreferences.getString(InfraredRemoteStore.STORAGE_KEY, null)
                    val irPreferencesBefore = irPreferences.all.toMap()
                    val collectionRawBefore = collectionPreferences.getString(AcSettingLearningStore.STORAGE_KEY, null)
                        ?: error("The source collection does not exist.")
                    val collectionPreferencesBefore = collectionPreferences.all.toMap()
                    val collections = AcSettingLearningJson.decode(collectionRawBefore)
                    val session = requireNotNull(collections.singleOrNull { it.id == sessionId }) { "The requested source session does not exist uniquely." }
                    require(session.deviceId == deviceId && session.mode == AcLearningMode.SWING) { "The source session is not this device's swing collection." }
                    val candidate = requireNotNull(session.captures.singleOrNull { it.id == captureId }) { "The requested representative capture does not exist uniquely." }
                    val sessionHash = sha256(AcSettingLearningJson.encode(listOf(session)))
                    val signalHash = acLearningRawFingerprint(candidate.signal)
                    result.putString("candidate_session_sha256", sessionHash)
                    result.putString("candidate_signal_sha256", signalHash)
                    result.putString("source_collection_sha256", sha256(collectionRawBefore))
                    result.putInt("source_session_revision", session.revision)
                    checkExpectedHash("expectedSessionSha256", sessionHash, required = !dryRun)
                    checkExpectedHash("expectedSignalSha256", signalHash, required = !dryRun)
                    val device = requireNotNull(before.singleOrNull { it.id == deviceId }) { "The requested device does not exist uniquely." }
                    val plan = planAcCollectedSwingRegistration(device, session)
                    require(plan.sourceCaptureId == captureId) { "The representative capture is not the current latest accepted source; repeat dry run." }
                    // Read-only capability validation must not alter the selected waveform or carrier.
                    require(phonePlaybackSignal(plan.action, PhoneInfraredSender(target).capabilities()) == candidate.signal) {
                        "Phone playback would change the collected waveform; nothing was saved."
                    }
                    val updated = before.map { if (it.id == deviceId) plan.device else it }
                    val plannedJson = InfraredRemoteJson.encode(updated)
                    require(device.actions.all { prior -> plan.device.actions.singleOrNull { it.id == prior.id } == prior }) { "An existing action changed; nothing was saved." }
                    require(before.filterNot { it.id == deviceId } == updated.filterNot { it.id == deviceId }) { "A different device changed; nothing was saved." }
                    // Compare all IR preferences and the entire collection document immediately before
                    // the sole commit. This is optimistic conflict detection, not a global transaction.
                    require(store.load() == before && irPreferences.getString(InfraredRemoteStore.STORAGE_KEY, null) == irRawBefore && irPreferences.all == irPreferencesBefore) {
                        "IR preferences changed while preparing registration; nothing was saved."
                    }
                    require(collectionPreferences.getString(AcSettingLearningStore.STORAGE_KEY, null) == collectionRawBefore && collectionPreferences.all == collectionPreferencesBefore) {
                        "Source collections changed while preparing registration; nothing was saved."
                    }
                    if (!dryRun && updated != before) store.save(updated, expected = before)
                    val actual = store.load()
                    require(actual == if (dryRun) before else updated) { "Saved IR data differs from the reviewed plan." }
                    require(irPreferences.all - InfraredRemoteStore.STORAGE_KEY == irPreferencesBefore - InfraredRemoteStore.STORAGE_KEY) { "Other preferences or device selection changed unexpectedly." }
                    require(collectionPreferences.getString(AcSettingLearningStore.STORAGE_KEY, null) == collectionRawBefore && collectionPreferences.all == collectionPreferencesBefore) { "The source collection changed unexpectedly." }
                    result.putBoolean("registered", !dryRun)
                    result.putBoolean("dry_run", dryRun)
                    result.putString("target_package", target.packageName)
                    result.putString("device_id", deviceId)
                    result.putString("device_name", device.name)
                    result.putString("session_id", session.id)
                    result.putString("representative_capture_id", plan.sourceCaptureId)
                    result.putStringArrayList("source_capture_ids", ArrayList(plan.sourceCaptureIds))
                    result.putString("planned_action_id", plan.action.id)
                    result.putString("action_id", actual.single { it.id == deviceId }.acSwingActionId)
                    result.putString("old_swing_action_id", device.acSwingActionId)
                    result.putBoolean("action_added", !dryRun && plan.added)
                    result.putInt("planned_added_count", if (plan.added) 1 else 0)
                    result.putInt("added_count", if (!dryRun && plan.added) 1 else 0)
                    result.putBoolean("binding_changed", !dryRun && device.acSwingActionId != plan.device.acSwingActionId)
                    result.putBoolean("original_actions_preserved", true)
                    result.putBoolean("other_devices_preserved", true)
                    result.putBoolean("other_preferences_preserved", true)
                    result.putBoolean("selection_preserved", true)
                    result.putBoolean("source_collection_preserved", true)
                    result.putBoolean("raw_signal_preserved", true)
                    result.putBoolean("infrared_emitted", false)
                    result.putString("before_sha256", sha256(InfraredRemoteJson.encode(before)))
                    result.putString("planned_after_sha256", sha256(plannedJson))
                    result.putString("actual_after_sha256", sha256(InfraredRemoteJson.encode(actual)))
                    result.putString("stream", "\n${if (dryRun) "Dry run" else "Registered"}: collected swing ${plan.sourceCaptureId}; ${if (plan.added) "one new learned action" else "reused exact learned action"}. No infrared emitted.\n")
                }
            }
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putBoolean("registered", false)
            result.putBoolean("infrared_emitted", false)
            result.putString("error", "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            result.putString("stream", "\nCollected swing registration stopped: ${error.message.orEmpty()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun strictFlag(key: String): Boolean = request.getString(key)?.toBooleanStrictOrNull()
        ?: if (!request.containsKey(key)) false else error("$key must be true or false.")
    private fun requiredString(key: String): String = request.getString(key)?.also { require(it.isNotBlank()) { "$key must not be blank." } }
        ?: error("$key is required.")
    private fun checkExpectedHash(key: String, actual: String, required: Boolean) {
        if (!request.containsKey(key)) {
            require(!required) { "$key is required for confirmed registration; repeat dry run." }
            return
        }
        val expected = request.getString(key)
        require(expected != null && expected.matches(Regex("[a-f0-9]{64}")) && expected == actual) { "$key differs from the current source; repeat dry run." }
    }
    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private companion object { const val TARGET_PACKAGE = "io.github.ninbyo02.lami" }
}
