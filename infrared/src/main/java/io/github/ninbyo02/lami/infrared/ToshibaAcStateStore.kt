package io.github.ninbyo02.lami.infrared

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException

data class ToshibaAcSavedState(val desired: ToshibaAcState, val lastSent: ToshibaAcState? = null)

/** Phone-side settings only: lastSent never asserts the appliance's current or received state. */
class ToshibaAcStateStore(context: Context) {
    private val preferences: SharedPreferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun get(deviceId: String): ToshibaAcSavedState {
        require(deviceId.isNotBlank())
        return try {
            val raw = preferences.getString(deviceId, null) ?: return ToshibaAcSavedState(ToshibaAcState())
            val tokenizer = JSONTokener(raw)
            val root = tokenizer.nextValue()
            require(root is JSONObject && tokenizer.nextClean() == '\u0000')
            require(root.keys().asSequence().toSet() == setOf("version", "model", "desired", "lastSent"))
            require(root.get("version") is Int && root.get("model") == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
            val version = root.getInt("version")
            require(version == 1 || version == 2)
            // Version 1 is read without mutation. The next explicit save writes fixed-point v2.
            ToshibaAcSavedState(read(root.getJSONObject("desired"), version),
                if (root.isNull("lastSent")) null else read(root.getJSONObject("lastSent"), version))
        } catch (error: Exception) {
            throw IOException("保存したエアコン設定を読み取れません。登録済みの信号は保持されています。", error)
        }
    }

    fun save(deviceId: String, state: ToshibaAcSavedState) {
        require(deviceId.isNotBlank())
        val raw = JSONObject().put("version", 2).put("model", RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
            .put("desired", write(state.desired))
            .put("lastSent", state.lastSent?.let(::write) ?: JSONObject.NULL).toString()
        if (!preferences.edit().putString(deviceId, raw).commit()) throw IOException("エアコンの設定を保存できませんでした。")
    }

    fun remove(deviceId: String) { preferences.edit().remove(deviceId).apply() }

    private fun read(value: JSONObject, version: Int): ToshibaAcState {
        val temperatureKey = if (version == 1) "temperatureC" else "temperatureHalfDegrees"
        require(value.keys().asSequence().toSet() == setOf("power", "mode", temperatureKey, "fan"))
        require(value.get("power") is Boolean && value.get(temperatureKey) is Int &&
            value.get("mode") is String && value.get("fan") is String)
        val temperature = value.getInt(temperatureKey)
        if (version == 1) require(temperature in 17..30) else require(temperature == 32 || temperature in 34..60)
        val state = ToshibaAcState(value.getBoolean("power"), ToshibaAcMode.valueOf(value.getString("mode")),
            if (version == 1) temperature.toDouble() else temperature / 2.0, ToshibaAcFan.valueOf(value.getString("fan")))
        val normalized = normalizeToshibaAcState(state)
        require(normalized == state)
        return state
    }

    private fun write(state: ToshibaAcState): JSONObject {
        val normalized = normalizeToshibaAcState(state)
        require(normalized == state)
        return JSONObject().put("power", state.power).put("mode", state.mode.name)
            .put("temperatureHalfDegrees", state.temperatureHalfDegrees).put("fan", state.fan.name)
    }

    companion object { const val PREFERENCES_NAME = "lami_toshiba_ac_states" }
}
