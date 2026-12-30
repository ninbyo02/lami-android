package io.github.ninbyo02.lami.infrared

import android.content.SharedPreferences
import io.github.ninbyo02.remotest.RemoSignal
import io.github.ninbyo02.remotest.SavedRemoSignal
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

enum class IrPlaybackMode { SHORT_PRESS, ORIGINAL }

/** Provenance only; a compatible generated signal does not imply manufacturer certification. */
enum class IrSignalSource { LEARNED, PANASONIC_LIGHTING_COMPATIBLE, SONY_TV_COMPATIBLE, TOSHIBA_AC_COMPATIBLE }

data class IrRemoteAction(
    val id: String,
    val name: String,
    val signal: RemoSignal,
    val playbackMode: IrPlaybackMode = IrPlaybackMode.SHORT_PRESS,
    val transmitFrequencyKhz: Int? = null,
    val signalSource: IrSignalSource = IrSignalSource.LEARNED,
)

data class IrRemoteDevice(
    val id: String,
    val name: String,
    val category: String,
    val actions: List<IrRemoteAction> = emptyList(),
    val remoteModelId: String? = null,
    val acSwingActionId: String? = null,
)

class InfraredRemoteStore(private val preferences: SharedPreferences) {
    class ConflictException(val currentDevices: List<IrRemoteDevice>) :
        IOException("別の画面で登録内容が変更されました。最新の内容を確認してから、もう一度操作してください。")

    // Android shares the SharedPreferences instance for each file within a process. Use that
    // monitor for the whole operation, including maintenance tools using the same preferences.
    @Throws(IOException::class)
    fun load(): List<IrRemoteDevice> = synchronized(preferences) {
        readRaw()?.let(InfraredRemoteJson::decode).orEmpty()
    }

    /**
     * Compare the caller's snapshot and commit under the same lock. A null [expected] is
     * reserved for initial legacy import and requires the storage key to be absent.
     * [newPreferenceStrings] adds absent companion keys in the same commit (e.g. a TV host hint).
     */
    @Throws(IOException::class)
    fun save(
        devices: List<IrRemoteDevice>,
        expected: List<IrRemoteDevice>?,
        newPreferenceStrings: Map<String, String> = emptyMap(),
    ) = save(devices, expected, newPreferenceStrings) {}

    internal fun save(
        devices: List<IrRemoteDevice>,
        expected: List<IrRemoteDevice>?,
        newPreferenceStrings: Map<String, String> = emptyMap(),
        beforeCommit: () -> Unit,
    ) = synchronized(preferences) {
        require(STORAGE_KEY !in newPreferenceStrings)
        val rawBefore = readRaw()
        val current = rawBefore?.let(InfraredRemoteJson::decode).orEmpty()
        val matches = if (expected == null) rawBefore == null else current == expected
        if (!matches || newPreferenceStrings.keys.any(preferences::contains)) {
            throw ConflictException(current)
        }

        val encoded = InfraredRemoteJson.encode(devices)
        val changes = newPreferenceStrings.toMutableMap()
        if (rawBefore == null || current != devices) changes[STORAGE_KEY] = encoded
        if (changes.isEmpty()) return@synchronized

        beforeCommit()
        try {
            commit(changes)
        } catch (error: Exception) {
            val failure = IOException("リモコンを保存できませんでした。端末の空き容量などを確認してください。", error)
            // A failed SharedPreferences commit can still change its in-memory values.
            // Restore only keys that still hold our attempted values, with the original raw JSON.
            try {
                val restore = mutableMapOf<String, String?>()
                changes.forEach { (key, value) ->
                    if (preferences.getString(key, null) == value) {
                        restore[key] = if (key == STORAGE_KEY) rawBefore else null
                    }
                }
                if (restore.isNotEmpty()) commit(restore)
            } catch (restoreError: Exception) {
                failure.addSuppressed(restoreError)
                throw IOException("リモコンの保存と元のデータの復元に失敗しました。保存領域を確認してください。", failure)
            }
            throw failure
        }
    }

    private fun readRaw(): String? = try {
        preferences.getString(STORAGE_KEY, null)
    } catch (exception: ClassCastException) {
        throw IOException("保存したリモコンを読み取れません。元のデータは保持されています。", exception)
    }

    private fun commit(changes: Map<String, String?>) {
        val editor = preferences.edit()
        changes.forEach { (key, value) ->
            if (value == null) editor.remove(key) else editor.putString(key, value)
        }
        if (!editor.commit()) throw IOException("SharedPreferences commit failed")
    }

    companion object {
        const val PREFERENCES_NAME = "lami_infrared"
        const val STORAGE_KEY = "infrared_devices"
    }
}

/** The same validated document is used for local storage and explicit import/export. */
object InfraredRemoteJson {
    const val MAX_JSON_BYTES = 512 * 1024
    private const val VERSION = 1

    @Throws(IOException::class)
    fun encode(devices: List<IrRemoteDevice>): String = documentOperation {
        validateDevices(devices)
        val deviceArray = JSONArray()
        devices.forEach { device ->
            val actions = JSONArray()
            device.actions.forEach { action ->
                actions.put(
                    JSONObject()
                        .put("id", action.id)
                        .put("name", action.name)
                        .put("playbackMode", action.playbackMode.name)
                        .put("signal", JSONObject(action.signal.toJson()))
                        .apply {
                            action.transmitFrequencyKhz?.let { put("transmitFrequencyKhz", it) }
                            if (action.signalSource != IrSignalSource.LEARNED) {
                                put("signalSource", action.signalSource.name)
                            }
                        },
                )
            }
            deviceArray.put(
                JSONObject()
                    .put("id", device.id)
                    .put("name", device.name)
                    .put("category", device.category)
                    .put("actions", actions)
                    .apply {
                        device.remoteModelId?.let { put("remoteModelId", it) }
                        device.acSwingActionId?.let { put("acSwingActionId", it) }
                    },
            )
        }
        JSONObject().put("version", VERSION).put("devices", deviceArray).toString().also(::checkSize)
    }

    @Throws(IOException::class)
    fun decode(json: String): List<IrRemoteDevice> = documentOperation {
        checkSize(json)
        val tokenizer = JSONTokener(json)
        val root = tokenizer.nextValue()
        require(root is JSONObject && tokenizer.nextClean() == '\u0000') {
            "リモコンのデータは 1 個の JSON オブジェクトである必要があります。"
        }
        val version = root.get("version")
        require(version is Int && version == VERSION) { "対応していないリモコンのバージョンです。" }
        val devices = root.getJSONArray("devices")
        List(devices.length()) { deviceIndex ->
            val device = devices.getJSONObject(deviceIndex)
            val actions = device.getJSONArray("actions")
            IrRemoteDevice(
                id = requiredString(device, "id"),
                name = requiredString(device, "name"),
                category = requiredString(device, "category"),
                actions = List(actions.length()) { actionIndex ->
                    val action = actions.getJSONObject(actionIndex)
                    IrRemoteAction(
                        id = requiredString(action, "id"),
                        name = requiredString(action, "name"),
                        signal = RemoSignal.parse(action.getJSONObject("signal").toString()),
                        playbackMode = IrPlaybackMode.valueOf(requiredString(action, "playbackMode")),
                        transmitFrequencyKhz = optionalTransmitFrequency(action),
                        signalSource = optionalSignalSource(action),
                    )
                },
                remoteModelId = optionalRemoteModelId(device),
                acSwingActionId = optionalAcSwingActionId(device),
            )
        }.also(::validateDevices)
    }

    private fun requiredString(item: JSONObject, key: String): String {
        val value = item.get(key)
        require(value is String) { "$key は文字列である必要があります。" }
        return value
    }

    private fun optionalTransmitFrequency(item: JSONObject): Int? {
        val key = "transmitFrequencyKhz"
        if (!item.has(key) || item.isNull(key)) return null
        val value = item.get(key)
        require(value is Int && value in 30..80) { "送信周波数は 30〜80 kHz の整数である必要があります。" }
        return value
    }

    private fun optionalSignalSource(item: JSONObject): IrSignalSource {
        val key = "signalSource"
        if (!item.has(key) || item.isNull(key)) return IrSignalSource.LEARNED
        return IrSignalSource.valueOf(requiredString(item, key))
    }

    private fun optionalRemoteModelId(item: JSONObject): String? {
        val key = "remoteModelId"
        if (!item.has(key) || item.isNull(key)) return null
        // Unknown IDs survive import/export so a newer layout is not silently discarded.
        return requiredString(item, key).also {
            require(it.isNotBlank()) { "リモコンの型番IDが空です。" }
        }
    }

    private fun optionalAcSwingActionId(item: JSONObject): String? {
        val key = "acSwingActionId"
        if (!item.has(key) || item.isNull(key)) return null
        return requiredString(item, key).also {
            require(it.isNotBlank()) { "スイングに割り当てた操作のIDが空です。" }
        }
    }

    private fun checkSize(json: String) {
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) {
            "リモコンのデータが上限の 512 KiB を超えています。"
        }
    }

    private inline fun <T> documentOperation(operation: () -> T): T = try {
        operation()
    } catch (exception: JSONException) {
        throw documentError(exception)
    } catch (exception: IllegalArgumentException) {
        throw documentError(exception)
    }

    private fun documentError(cause: Exception) = IOException(
        "リモコンのデータを読み書きできません。元のデータは保持されています。${cause.message.orEmpty()}",
        cause,
    )
}

private fun validateDevices(devices: List<IrRemoteDevice>) {
    val deviceIds = HashSet<String>()
    val actionIds = HashSet<String>()
    devices.forEach { device ->
        require(device.id.isNotBlank() && deviceIds.add(device.id)) { "機器の ID が空か重複しています。" }
        require(device.name.isNotBlank()) { "機器名が空です。" }
        require(device.category.isNotBlank()) { "機器の種類が空です。" }
        require(device.remoteModelId == null || device.remoteModelId.isNotBlank()) { "リモコンの型番IDが空です。" }
        require(device.acSwingActionId == null || (device.acSwingActionId.isNotBlank() &&
            device.actions.count { it.id == device.acSwingActionId } == 1)) {
            "スイングに割り当てた操作が同じ機器内に見つかりません。"
        }
        device.actions.forEach { action ->
            require(action.id.isNotBlank() && actionIds.add(action.id)) { "操作の ID が空か重複しています。" }
            require(action.name.isNotBlank()) { "操作名が空です。" }
            require(action.transmitFrequencyKhz == null || action.transmitFrequencyKhz in 30..80) {
                "送信周波数は 30〜80 kHz の整数である必要があります。"
            }
            // Also protects against a mutable waveform list being changed after construction.
            RemoSignal(action.signal.format, action.signal.freq, action.signal.data)
        }
    }
}

/** Explicit legacy import only: source preferences and all existing devices remain untouched. */
@Throws(IOException::class)
fun importLegacySignals(
    devices: List<IrRemoteDevice>,
    signals: List<SavedRemoSignal>,
): List<IrRemoteDevice> {
    // Validate the entire source before deciding which entries are already present.
    val sourceDevice = IrRemoteDevice(
        id = "legacy-remo-signals",
        name = "未分類",
        category = "その他",
        actions = signals.map { IrRemoteAction(it.id, it.name, it.signal) },
    )
    InfraredRemoteJson.encode(devices)
    InfraredRemoteJson.encode(listOf(sourceDevice))
    val existingActionIds = devices.flatMap { it.actions }.mapTo(HashSet()) { it.id }
    val newActions = sourceDevice.actions.filterNot { it.id in existingActionIds }
    if (newActions.isEmpty()) return devices

    val deviceIds = devices.mapTo(HashSet()) { it.id }
    val baseId = sourceDevice.id
    var deviceId = baseId
    var suffix = 2
    while (deviceId in deviceIds) deviceId = "$baseId-${suffix++}"
    return (devices + sourceDevice.copy(id = deviceId, actions = newActions)).also {
        InfraredRemoteJson.encode(it)
    }
}
