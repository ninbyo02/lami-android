package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import org.json.JSONObject

/** Separate private preferences: never modifies registered signals, chat permissions or voice settings. */
internal class AndroidLightingPercentStore(context: Context) : LightingPercentStore {
    private val prefs = context.getSharedPreferences("lami_lighting_percent", Context.MODE_PRIVATE)

    override fun read(deviceId: String): LightingPercentProfile? = synchronized(lock) { readLocked(deviceId) }

    override fun compareAndSet(deviceId: String, expected: LightingPercentProfile?, next: LightingPercentProfile?): Boolean = synchronized(lock) {
        if (readLocked(deviceId) != expected) return@synchronized false
        val editor = prefs.edit()
        if (next == null) editor.remove(deviceId) else editor.putString(deviceId, JSONObject().apply {
            put("version", 1); put("revision", next.revision); put("channel", next.channel)
            put("calibratedSteps", next.calibratedSteps ?: JSONObject.NULL)
            put("calibrationPresses", next.calibrationPresses ?: JSONObject.NULL)
            put("pending", next.pending)
        }.toString())
        check(editor.commit()) { "照明の％設定を保存できませんでした。" }
        true
    }

    private fun readLocked(deviceId: String): LightingPercentProfile? {
        val raw = prefs.getString(deviceId, null) ?: return null
        val json = JSONObject(raw)
        check(json.getInt("version") == 1) { "照明の％設定の形式を確認できません。" }
        return LightingPercentProfile(json.getString("revision"), json.getInt("channel"),
            if (json.isNull("calibratedSteps")) null else json.getInt("calibratedSteps"),
            if (json.isNull("calibrationPresses")) null else json.getInt("calibrationPresses"), json.getBoolean("pending"))
    }

    companion object { private val lock = Any() }
}
