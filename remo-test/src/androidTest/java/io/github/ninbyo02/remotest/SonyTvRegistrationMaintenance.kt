package io.github.ninbyo02.remotest

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import io.github.ninbyo02.lami.infrared.InfraredRemoteJson
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.SONY_TV_OPERATIONS
import io.github.ninbyo02.lami.infrared.SonyTvConnection
import io.github.ninbyo02.lami.infrared.SonyTvOperation
import io.github.ninbyo02.lami.infrared.appendSonyTvActions
import io.github.ninbyo02.lami.infrared.identifySonyTvAction
import java.security.MessageDigest
import java.net.URI
import java.text.Normalizer
import java.util.Locale

/**
 * Explicit, LAMI-targeted TV registration; deliberately not a JUnit test.
 *
 * Requires an existing recognizable Sony TV power action and an explicit 40 kHz request. It
 * appends missing infrared controls and assigns the explicitly requested handset's layout model,
 * retaining every existing action, other device, and selection. The
 * Bluetooth microphone is not an infrared control and is not part of this operation. No sender
 * or network client is referenced here, including for dry runs.
 */
class SonyTvRegistrationMaintenance : Instrumentation() {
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
            val deviceId = requireNotNull(request.getString("registerTvDeviceId")) {
                "registerTvDeviceId is required."
            }.also { require(it.isNotBlank()) { "Device ID must not be blank." } }
            val expectedCarrier = requireNotNull(request.getString("expectedFrequencyKhz")?.toIntOrNull()) {
                "expectedFrequencyKhz is required."
            }.also { require(it == 40) { "Sony TV registration requires an explicit 40 kHz carrier." } }
            val operations = SONY_TV_OPERATIONS
            require(operations.size == 56 && operations.toSet().size == 56) {
                "The expected 56-operation infrared definition is unavailable."
            }
            val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val store = InfraredRemoteStore(preferences)

            synchronized(preferences) {
                val before = store.load()
                val rawBefore = preferences.getString(InfraredRemoteStore.STORAGE_KEY, null)
                val selectionBefore = preferences.getString(SELECTION_KEY, null)
                val device = requireNotNull(before.singleOrNull { it.id == deviceId }) {
                    "The requested existing device was not found uniquely."
                }
                require(device.category == "テレビ") { "The requested device must have the television category." }
                request.getString("expectedDeviceName")?.let { expected ->
                    require(device.name == expected) { "The device name changed; registration was not started." }
                }
                require(device.actions.any { identifySonyTvAction(it) == SonyTvOperation.POWER }) {
                    "An existing recognizable Sony TV power action is required."
                }
                val registration = appendSonyTvActions(device.actions, operations)
                val modelId = RemoteModel.SONY_RMF_TX400J.id
                val metadataChangeRequired = device.remoteModelId != modelId
                val hintKey = TEXT_HOST_HINT_PREFIX + device.id
                val requestedHint = request.getString("tvTextHostHint")?.let(::normalizedTvTextHost)
                val hintBefore = preferences.getString(hintKey, null)
                if (requestedHint != null && hintBefore != null) {
                    require(normalizedTvTextHost(hintBefore) == requestedHint) {
                        "The existing TV text host hint differs; nothing was changed."
                    }
                }
                val hintToSave = requestedHint?.takeIf { hintBefore == null }
                val updated = before.map { prior ->
                    if (prior.id == device.id) prior.copy(actions = registration.actions, remoteModelId = modelId) else prior
                }
                val encodedAfter = InfraredRemoteJson.encode(updated)
                require(before.all { prior ->
                    val next = updated.single { it.id == prior.id }
                    prior.id == device.id || next == prior
                }) { "A non-target device changed; registration was not saved." }
                require(device.actions.all { prior -> registration.actions.singleOrNull { it.id == prior.id } == prior }) {
                    "An existing action changed; registration was not saved."
                }
                require(operations.all { operation -> registration.actions.any { identifySonyTvAction(it) == operation } }) {
                    "The prepared registration does not contain all 56 infrared controls."
                }
                require(store.load() == before &&
                    preferences.getString(InfraredRemoteStore.STORAGE_KEY, null) == rawBefore &&
                    preferences.getString(SELECTION_KEY, null) == selectionBefore &&
                    preferences.getString(hintKey, null) == hintBefore) {
                    "Preferences changed while preparing registration; nothing was saved."
                }
                // An existing complete set may still need its explicit model metadata registered.
                // Commit document and an optional non-secret host hint together, after the same
                // whole-document and fresh-load checks used for a regular store write. Only these
                // requested keys are changed; connection credentials are never read or written.
                if (!dryRun && (updated != before || hintToSave != null)) {
                    val editor = preferences.edit()
                    if (updated != before) editor.putString(InfraredRemoteStore.STORAGE_KEY, encodedAfter)
                    if (hintToSave != null) editor.putString(hintKey, hintToSave)
                    check(editor.commit()) { "The prepared TV registration could not be saved." }
                }
                val actual = store.load()
                require(actual == if (dryRun) before else updated) {
                    "Saved data did not match the prepared registration."
                }
                require(preferences.getString(SELECTION_KEY, null) == selectionBefore) {
                    "Device selection changed unexpectedly."
                }
                val expectedHint = if (dryRun) hintBefore else hintToSave ?: hintBefore
                require(preferences.getString(hintKey, null) == expectedHint) {
                    "The saved TV text host hint did not match the requested change."
                }

                result.putBoolean("registered", !dryRun)
                result.putBoolean("dry_run", dryRun)
                result.putString("target_package", target.packageName)
                result.putString("device_id", device.id)
                result.putString("device_name", device.name)
                result.putInt("frequency_khz", expectedCarrier)
                result.putInt("added_count", registration.addedCount)
                result.putInt("skipped_count", registration.skippedCount)
                result.putInt("requested_operation_count", operations.size)
                result.putString("remote_model_id", actual.single { it.id == device.id }.remoteModelId)
                result.putString("planned_remote_model_id", modelId)
                result.putBoolean("metadata_change_required", metadataChangeRequired)
                result.putBoolean("metadata_updated", !dryRun && metadataChangeRequired)
                result.putBoolean("tv_text_hint_saved", !dryRun && hintToSave != null)
                result.putBoolean("infrared_only", true)
                result.putBoolean("microphone_included", false)
                result.putBoolean("original_actions_preserved", true)
                result.putBoolean("other_devices_preserved", true)
                result.putBoolean("selection_preserved", true)
                result.putBoolean("infrared_emitted", false)
                result.putString("before_sha256", sha256(InfraredRemoteJson.encode(before)))
                result.putString("planned_after_sha256", sha256(encodedAfter))
                result.putString("actual_after_sha256", sha256(InfraredRemoteJson.encode(actual)))
                result.putString("stream", "\n" + if (dryRun) {
                    "Dry run: ${registration.addedCount} missing Sony TV operations can be added; ${registration.skippedCount} existing operations are retained. No infrared emitted.\n"
                } else {
                    "Registered ${registration.addedCount} missing Sony TV operations; retained ${registration.skippedCount} existing operations. No infrared emitted.\n"
                })
            }
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putBoolean("registered", false)
            result.putBoolean("infrared_emitted", false)
            result.putString("error", "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            result.putString("stream", "\nSony TV registration stopped: ${error.message.orEmpty()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** Validates an origin without making a network request or reading/writing connection keys. */
    private fun normalizedTvTextHost(input: String): String {
        val validated = SonyTvConnection(input, "")
        val host = Normalizer.normalize(validated.host, Normalizer.Form.NFKC).trim()
        val uri = URI(if (host.contains("://")) host else "http://$host")
        val scheme = uri.scheme.lowercase(Locale.ROOT)
        val defaultPort = if (scheme == "https") 443 else 80
        val port = if (uri.port == defaultPort) -1 else uri.port
        return URI(scheme, null, uri.host, port, null, null, null).toASCIIString()
    }

    private companion object {
        const val TARGET_PACKAGE = "io.github.ninbyo02.lami"
        const val SELECTION_KEY = "selected_device_id"
        const val TEXT_HOST_HINT_PREFIX = "tv_text_host_hint_"
    }
}
