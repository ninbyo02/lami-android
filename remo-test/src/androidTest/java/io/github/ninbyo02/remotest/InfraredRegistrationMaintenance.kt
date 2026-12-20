package io.github.ninbyo02.remotest

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import io.github.ninbyo02.lami.infrared.InfraredRemoteJson
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PANASONIC_LIGHTING_DAILY_OPERATIONS
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.appendPanasonicLightingActions
import io.github.ninbyo02.lami.infrared.identifyPanasonicLightingPreset
import io.github.ninbyo02.lami.infrared.preferredPanasonicLightingSettings
import java.security.MessageDigest

/**
 * An explicit registration operation, not a JUnit test and never part of the normal test suite.
 *
 * Runs under LAMI's own Context so Android owns preference loading, backup recovery and commits.
 * Requires an existing generated full-on action and explicit matching device/channel/carrier
 * arguments. It appends requested missing operations, never replaces learned actions, never
 * changes selection and never references an infrared sender or a Remo network client.
 *
 * Use either dryRun=true or confirmRegistration=true, never both. includeConfiguration must be
 * explicitly true/false; true registers a channel-confirmation button but does not transmit it.
 * Optional remoteModelId=panasonic-hk9488 assigns that explicit layout even if no controls are
 * missing. Omitting the argument retains the device's existing model metadata.
 */
class InfraredRegistrationMaintenance : Instrumentation() {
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
            val dryRun = request.getString("dryRun") == "true"
            val confirmed = request.getString("confirmRegistration") == "true"
            require(dryRun.xor(confirmed)) {
                "Specify exactly one of dryRun=true or confirmRegistration=true."
            }
            val deviceId = requireNotNull(request.getString("registerLightingDeviceId")) {
                "registerLightingDeviceId is required."
            }.also { require(it.isNotBlank()) { "Device ID must not be blank." } }
            val expectedChannel = requireNotNull(request.getString("expectedChannel")?.toIntOrNull()) {
                "expectedChannel is required."
            }.also { require(it in 1..3) { "Expected channel must be 1, 2 or 3." } }
            val expectedCarrier = requireNotNull(request.getString("expectedFrequencyKhz")?.toIntOrNull()) {
                "expectedFrequencyKhz is required."
            }.also { require(it == 36 || it == 38) { "Expected carrier must be 36 or 38 kHz." } }
            val includeConfiguration = requireNotNull(
                request.getString("includeConfiguration")?.toBooleanStrictOrNull(),
            ) { "includeConfiguration=true/false is required." }
            val requestedModelId = if (request.containsKey("remoteModelId")) {
                requireNotNull(request.getString("remoteModelId")) {
                    "remoteModelId must be panasonic-hk9488 when specified."
                }.also {
                    require(it == RemoteModel.PANASONIC_HK9488.id) {
                        "Only the explicit Panasonic HK9488 lighting model is supported."
                    }
                }
            } else null
            val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val store = InfraredRemoteStore(preferences)

            synchronized(preferences) {
                val before = store.load()
                val rawBefore = preferences.getString(InfraredRemoteStore.STORAGE_KEY, null)
                val selectionBefore = preferences.getString(SELECTION_KEY, null)
                val device = requireNotNull(before.singleOrNull { it.id == deviceId }) {
                    "The requested existing device was not found uniquely."
                }
                require(device.category == "照明") { "The requested device must have the lighting category." }
                request.getString("expectedDeviceName")?.let { expected ->
                    require(device.name == expected) { "The device name changed; registration was not started." }
                }
                val settings = requireNotNull(preferredPanasonicLightingSettings(device.actions)) {
                    "An existing generated lighting setting is required."
                }
                require(settings.channel == expectedChannel && settings.frequencyKhz == expectedCarrier) {
                    "Existing channel/carrier no longer matches the explicitly requested setting."
                }
                require(device.actions.any { action ->
                    if (action.signalSource != IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE ||
                        (action.transmitFrequencyKhz ?: action.signal.frequencyKhz) != expectedCarrier) {
                        false
                    } else {
                        identifyPanasonicLightingPreset(action.signal)?.let { preset ->
                            preset.operation == PanasonicLightingOperation.FULL_ON &&
                                preset.channel == expectedChannel
                        } == true
                    }
                }) { "A matching existing generated full-on action is required." }

                val operations = PANASONIC_LIGHTING_DAILY_OPERATIONS +
                    if (includeConfiguration) listOf(PanasonicLightingOperation.CHANNEL_CONFIRM) else emptyList()
                val registration = appendPanasonicLightingActions(
                    device.actions, operations, settings.channel, settings.frequencyKhz,
                )
                val modelId = requestedModelId ?: device.remoteModelId
                val metadataChangeRequired = device.remoteModelId != modelId
                val updated = before.map { prior ->
                    if (prior.id == device.id) prior.copy(actions = registration.actions, remoteModelId = modelId) else prior
                }
                // Validate the entire new document before touching the existing preference value.
                val encodedAfter = InfraredRemoteJson.encode(updated)
                require(before.all { prior ->
                    val next = updated.single { it.id == prior.id }
                    prior.id == device.id || next == prior
                }) { "A non-target device changed; registration was not saved." }
                require(device.actions.all { prior -> registration.actions.singleOrNull { it.id == prior.id } == prior }) {
                    "An existing action changed; registration was not saved."
                }
                require(store.load() == before &&
                    preferences.getString(InfraredRemoteStore.STORAGE_KEY, null) == rawBefore &&
                    preferences.getString(SELECTION_KEY, null) == selectionBefore) {
                    "Preferences changed while preparing registration; nothing was saved."
                }
                // A complete operation set may still need its explicitly requested layout model.
                if (!dryRun && updated != before) store.save(updated, expected = before)
                val actual = store.load()
                require(actual == if (dryRun) before else updated) {
                    "Saved data did not match the prepared registration."
                }
                require(preferences.getString(SELECTION_KEY, null) == selectionBefore) {
                    "Device selection changed unexpectedly."
                }

                result.putBoolean("registered", !dryRun)
                result.putBoolean("dry_run", dryRun)
                result.putString("target_package", target.packageName)
                result.putString("device_id", device.id)
                result.putString("device_name", device.name)
                result.putInt("channel", settings.channel)
                result.putInt("frequency_khz", settings.frequencyKhz)
                result.putInt("added_count", registration.addedCount)
                result.putInt("skipped_count", registration.skippedCount)
                result.putInt("requested_operation_count", operations.size)
                result.putBoolean("configuration_included", includeConfiguration)
                result.putString("remote_model_id", actual.single { it.id == device.id }.remoteModelId)
                result.putString("planned_remote_model_id", modelId)
                result.putBoolean("metadata_change_required", metadataChangeRequired)
                result.putBoolean("metadata_updated", !dryRun && metadataChangeRequired)
                result.putBoolean("original_actions_preserved", true)
                result.putBoolean("other_devices_preserved", true)
                result.putBoolean("selection_preserved", true)
                result.putBoolean("infrared_emitted", false)
                result.putString("before_sha256", sha256(InfraredRemoteJson.encode(before)))
                result.putString("planned_after_sha256", sha256(encodedAfter))
                result.putString("actual_after_sha256", sha256(InfraredRemoteJson.encode(actual)))
                result.putString("stream", "\n" + if (dryRun) {
                    "Dry run: ${registration.addedCount} missing operations can be added; ${registration.skippedCount} existing operations are retained. No infrared emitted.\n"
                } else {
                    "Registered ${registration.addedCount} missing operations; retained ${registration.skippedCount} existing operations. No infrared emitted.\n"
                })
            }
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putBoolean("registered", false)
            result.putBoolean("infrared_emitted", false)
            result.putString("error", "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            result.putString("stream", "\nRegistration stopped: ${error.message.orEmpty()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val TARGET_PACKAGE = "io.github.ninbyo02.lami"
        const val SELECTION_KEY = "selected_device_id"
    }
}
