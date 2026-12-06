package io.github.ninbyo02.remotest

import android.content.SharedPreferences
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class SavedRemoSignal(
    val id: String,
    val name: String,
    val signal: RemoSignal,
)

class RemoSignalStore(private val preferences: SharedPreferences) {
    @Throws(IOException::class)
    fun load(): List<SavedRemoSignal> {
        val stored = try {
            preferences.getString(STORAGE_KEY, null)
        } catch (exception: ClassCastException) {
            throw IOException("保存済み信号のデータ形式が不正です。元のデータは保持されています。", exception)
        } ?: return emptyList()
        return RemoSignalStorageJson.decode(stored)
    }

    @Throws(IOException::class)
    fun save(items: List<SavedRemoSignal>) {
        val encoded = RemoSignalStorageJson.encode(items)
        if (!preferences.edit().putString(STORAGE_KEY, encoded).commit()) {
            throw IOException("信号を保存できませんでした。端末の空き容量などを確認してください。")
        }
    }

    private companion object {
        const val STORAGE_KEY = "saved_remo_signals"
    }
}

/** Parsing is all-or-nothing: a damaged entry never becomes an empty signal list. */
internal object RemoSignalStorageJson {
    private const val VERSION = 1

    @Throws(IOException::class)
    fun encode(items: List<SavedRemoSignal>): String = storageOperation {
        validateIds(items)
        val signals = JSONArray()
        items.forEach { item ->
            signals.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("signal", JSONObject(item.signal.toJson())),
            )
        }
        JSONObject().put("version", VERSION).put("signals", signals).toString()
    }

    @Throws(IOException::class)
    fun decode(json: String): List<SavedRemoSignal> = storageOperation {
        val root = JSONObject(json)
        val version = root.get("version")
        require(version is Int && version == VERSION) {
            "対応していない保存データのバージョンです: $version"
        }
        val signals = root.getJSONArray("signals")
        val items = List(signals.length()) { index ->
            val item = signals.getJSONObject(index)
            SavedRemoSignal(
                id = requiredString(item, "id"),
                name = requiredString(item, "name"),
                signal = RemoSignal.parse(item.getJSONObject("signal").toString()),
            )
        }
        validateIds(items)
        items
    }

    private fun requiredString(item: JSONObject, key: String): String {
        val value = item.get(key)
        require(value is String) { "$key は文字列である必要があります。" }
        return value
    }

    private fun validateIds(items: List<SavedRemoSignal>) {
        require(items.none { it.id.isBlank() }) { "信号のIDが空です。" }
        require(items.map { it.id }.distinct().size == items.size) { "信号のIDが重複しています。" }
    }

    private inline fun <T> storageOperation(operation: () -> T): T = try {
        operation()
    } catch (exception: JSONException) {
        throw storageError(exception)
    } catch (exception: IllegalArgumentException) {
        throw storageError(exception)
    }

    private fun storageError(exception: Exception): IOException = IOException(
        "保存済み信号を処理できません。元のデータは保持されています。${exception.message.orEmpty()}",
        exception,
    )
}
