package io.github.ninbyo02.remotest

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import io.github.ninbyo02.lami.infrared.InfraredRemoteJson
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.TOSHIBA_AC_PRESET_STATES
import io.github.ninbyo02.lami.infrared.appendToshibaAcActions
import io.github.ninbyo02.lami.infrared.bindToshibaAcSwing
import io.github.ninbyo02.lami.infrared.phonePlaybackSignal
import io.github.ninbyo02.lami.infrared.toshibaAcSwingCaptureProblem
import java.security.MessageDigest

/**
 * Explicit registration under LAMI's own Context, never part of the normal JUnit suite.
 * Creates a device only with createDevice=true and an explicit ID/name. An existing matching
 * AC keeps all prior actions, and only missing fixed-state presets and the confirmed handset
 * model are added. Optional swingActionId assigns an existing playable learned action without
 * changing its waveform or carrier. A confirmed assignment also requires its current raw-signal
 * SHA-256 from dry run. Capabilities are read, but no signal is sent and no network client,
 * desired-state store or TV credentials are used.
 */
class ToshibaAcRegistrationMaintenance : Instrumentation() {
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
            val deviceId = request.getString("deviceId")?.also {
                require(it.isNotBlank()) { "Device ID must not be blank." }
            } ?: error("deviceId is required.")
            val allowCreate = strictFlag("createDevice")
            val requestedName = request.getString("deviceName")?.also {
                require(it.isNotBlank()) { "deviceName must not be blank." }
            }
            val expectedName = request.getString("expectedDeviceName")?.also {
                require(it.isNotBlank()) { "expectedDeviceName must not be blank." }
            }
            val swingActionId = if (request.containsKey("swingActionId")) {
                requireNotNull(request.getString("swingActionId")) { "swingActionId must be a string." }
                    .also { require(it.isNotBlank()) { "swingActionId must not be blank." } }
            } else null
            require(!request.containsKey("expectedSwingSignalSha256") || swingActionId != null) {
                "expectedSwingSignalSha256 requires an explicit swingActionId."
            }
            val modelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id
            val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val store = InfraredRemoteStore(preferences)
            synchronized(preferences) {
                val before = store.load()
                val rawBefore = preferences.getString(InfraredRemoteStore.STORAGE_KEY, null)
                val preferencesBefore = preferences.all.toMap()
                val selectionBefore = preferences.getString(SELECTION_KEY, null)
                val existing = before.singleOrNull { it.id == deviceId }
                val createRequired = existing == null
                val device = if (existing == null) {
                    require(allowCreate) { "The requested device does not exist; createDevice=true is required." }
                    val name = requestedName ?: error("deviceName is required when creating a device.")
                    require(before.none { it.name == name }) {
                        "An existing device already uses the requested name; specify its existing deviceId."
                    }
                    IrRemoteDevice(deviceId, name, AC_CATEGORY)
                } else {
                    require(existing.category == AC_CATEGORY) { "The requested existing device must have the AC category." }
                    require(existing.remoteModelId == null || existing.remoteModelId == modelId) {
                        "The requested device already has a different handset model; nothing was changed."
                    }
                    requestedName?.let { require(existing.name == it) { "deviceName differs from the existing device." } }
                    existing
                }
                expectedName?.let { require(device.name == it) { "The requested device name changed; nothing was changed." } }
                require(before.none { prior -> prior.actions.any { it.id == deviceId } }) {
                    "The requested device ID collides with an existing action ID."
                }
                val registration = appendToshibaAcActions(device.actions)
                val modelDevice = device.copy(actions = registration.actions, remoteModelId = modelId)
                val updatedDevice = if (swingActionId == null) modelDevice else {
                    require(!createRequired && existing?.remoteModelId == modelId) {
                        "Swing assignment requires an existing device with this registered handset model."
                    }
                    val candidate = requireNotNull(device.actions.singleOrNull { it.id == swingActionId }) {
                        "The requested swing action was not found uniquely in this device."
                    }
                    val candidateHash = sha256(candidate.signal.toJson())
                    // Return this even when capture or playability validation stops the dry run.
                    result.putString("candidate_swing_signal_sha256", candidateHash)
                    if (!dryRun) {
                        val expectedHash = request.getString("expectedSwingSignalSha256")
                        require(expectedHash != null && expectedHash.matches(Regex("[a-f0-9]{64}")) &&
                            expectedHash == candidateHash) {
                            "The swing signal SHA-256 differs or is missing; repeat dry run and verify the captured action."
                        }
                    }
                    val bound = bindToshibaAcSwing(modelDevice, swingActionId)
                    toshibaAcSwingCaptureProblem(candidate)?.let { throw IllegalArgumentException(it) }
                    phonePlaybackSignal(candidate, PhoneInfraredSender(target).capabilities())
                    bound
                }
                val metadataRequired = device.remoteModelId != modelId
                val swingBindingRequired = device.acSwingActionId != updatedDevice.acSwingActionId
                val updated = if (createRequired) before + updatedDevice else before.map {
                    if (it.id == deviceId) updatedDevice else it
                }
                val encodedAfter = InfraredRemoteJson.encode(updated)
                require(before.all { prior ->
                    prior.id == deviceId || updated.singleOrNull { it.id == prior.id } == prior
                }) { "A non-target device changed; nothing was saved." }
                require(device.actions.all { prior -> registration.actions.singleOrNull { it.id == prior.id } == prior }) {
                    "An existing action changed; nothing was saved."
                }
                require(store.load() == before &&
                    preferences.getString(InfraredRemoteStore.STORAGE_KEY, null) == rawBefore &&
                    preferences.all == preferencesBefore) {
                    "Preferences changed while preparing registration; nothing was saved."
                }
                if (!dryRun && updated != before) store.save(updated, expected = before)
                val actual = store.load()
                require(actual == if (dryRun) before else updated) { "Saved data differs from the prepared registration." }
                val unchangedKeys = preferencesBefore - InfraredRemoteStore.STORAGE_KEY
                require(preferences.all - InfraredRemoteStore.STORAGE_KEY == unchangedKeys &&
                    preferences.getString(SELECTION_KEY, null) == selectionBefore) {
                    "Other preferences or device selection changed unexpectedly."
                }
                result.putBoolean("registered", !dryRun)
                result.putBoolean("dry_run", dryRun)
                result.putString("target_package", target.packageName)
                result.putString("device_id", deviceId)
                result.putString("device_name", device.name)
                result.putBoolean("device_creation_required", createRequired)
                result.putBoolean("created_device", !dryRun && createRequired)
                result.putInt("frequency_khz", 38)
                result.putInt("added_count", registration.addedCount)
                result.putInt("skipped_count", registration.skippedCount)
                result.putInt("requested_operation_count", TOSHIBA_AC_PRESET_STATES.size)
                result.putString("remote_model_id", actual.singleOrNull { it.id == deviceId }?.remoteModelId)
                result.putString("planned_remote_model_id", modelId)
                result.putBoolean("metadata_change_required", metadataRequired)
                result.putBoolean("metadata_updated", !dryRun && metadataRequired)
                result.putString("ac_swing_action_id", actual.singleOrNull { it.id == deviceId }?.acSwingActionId)
                result.putString("planned_ac_swing_action_id", updatedDevice.acSwingActionId)
                result.putBoolean("swing_binding_change_required", swingBindingRequired)
                result.putBoolean("swing_binding_updated", !dryRun && swingBindingRequired)
                result.putBoolean("original_actions_preserved", true)
                result.putBoolean("other_devices_preserved", true)
                result.putBoolean("selection_preserved", true)
                result.putBoolean("other_preferences_preserved", true)
                result.putBoolean("infrared_emitted", false)
                result.putString("before_sha256", sha256(InfraredRemoteJson.encode(before)))
                result.putString("planned_after_sha256", sha256(encodedAfter))
                result.putString("actual_after_sha256", sha256(InfraredRemoteJson.encode(actual)))
                result.putString("stream", "\n" + if (dryRun) {
                    "Dry run: ${registration.addedCount} missing Toshiba AC presets can be added; no infrared emitted.\n"
                } else {
                    "Registered ${registration.addedCount} missing Toshiba AC presets; retained ${registration.skippedCount} existing presets. No infrared emitted.\n"
                })
            }
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putBoolean("registered", false)
            result.putBoolean("infrared_emitted", false)
            result.putString("error", "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            result.putString("stream", "\nToshiba AC registration stopped: ${error.message.orEmpty()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun strictFlag(key: String): Boolean = request.getString(key)?.toBooleanStrictOrNull()
        ?: if (!request.containsKey(key)) false else error("$key must be true or false.")

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val TARGET_PACKAGE = "io.github.ninbyo02.lami"
        const val AC_CATEGORY = "エアコン"
        const val SELECTION_KEY = "selected_device_id"
    }
}
