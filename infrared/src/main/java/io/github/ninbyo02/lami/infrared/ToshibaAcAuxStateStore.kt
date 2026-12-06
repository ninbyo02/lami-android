package io.github.ninbyo02.lami.infrared

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException

/** Selected values and a phone-side transmission log, never appliance state or a countdown. */
data class ToshibaAcAuxSavedState(
    val timerSelection: ToshibaAcTimerSelection = ToshibaAcTimerSelection(),
    val direction: ToshibaAcDirection? = null,
    val lastSentLabel: String? = null,
)

/** Isolated from normal operating settings and learned signals; reads never create or migrate data. */
class ToshibaAcAuxStateStore(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE))

    fun get(deviceId: String): ToshibaAcAuxSavedState = synchronized(lock) {
        require(deviceId.isNotBlank())
        readRaw(deviceId)?.let(::decode) ?: ToshibaAcAuxSavedState()
    }

    fun save(deviceId: String, state: ToshibaAcAuxSavedState) = synchronized(lock) {
        require(deviceId.isNotBlank())
        val before = readRaw(deviceId)
        // Do not replace an unreadable record with defaults after a failed UI load.
        before?.let(::decode)
        val encoded = encode(state)
        if (encoded != before) commit(deviceId, before, encoded)
    }

    /** Explicit device removal deletes only its auxiliary record, retaining all other devices. */
    fun remove(deviceId: String) = synchronized(lock) {
        require(deviceId.isNotBlank())
        val before = readRaw(deviceId)
        if (before != null) commit(deviceId, before, null)
    }

    private fun readRaw(deviceId: String): String? = try { preferences.getString(deviceId, null) }
        catch (error: ClassCastException) { throw IOException("保存した補助操作の形式が不正です。元の記録は保持しています。", error) }

    private fun commit(deviceId: String, before: String?, after: String?) {
        if (readRaw(deviceId) != before) throw IOException("補助操作の記録が更新されました。画面を開き直してください。")
        val saved = try { edit(deviceId, after) } catch (error: RuntimeException) {
            restore(deviceId, before)
            throw IOException("補助操作の記録を保存できませんでした。元の記録を復元しました。", error)
        }
        if (!saved) {
            // A failed SharedPreferences commit may still have changed its in-memory map.
            restore(deviceId, before)
            throw IOException("補助操作の記録を保存できませんでした。元の記録を復元しました。")
        }
    }

    private fun edit(deviceId: String, raw: String?): Boolean = preferences.edit().let {
        if (raw == null) it.remove(deviceId) else it.putString(deviceId, raw)
        it.commit()
    }

    private fun restore(deviceId: String, before: String?) {
        try {
            if (!edit(deviceId, before)) throw IOException("元の補助操作の記録を復元できませんでした。保存領域を確認してください。")
        } catch (error: RuntimeException) { throw IOException("元の補助操作の記録を復元できませんでした。", error) }
    }

    private fun encode(state: ToshibaAcAuxSavedState): String {
        validateLabel(state.lastSentLabel)
        ToshibaAcTimerSelection(state.timerSelection.onMinutes, state.timerSelection.offMinutes)
        return JSONObject().put("version", 1)
            .put("timerSelection", JSONObject()
                .put("onMinutes", state.timerSelection.onMinutes ?: JSONObject.NULL)
                .put("offMinutes", state.timerSelection.offMinutes ?: JSONObject.NULL))
            .put("direction", state.direction?.name ?: JSONObject.NULL)
            .put("lastSentLabel", state.lastSentLabel ?: JSONObject.NULL).toString()
    }

    private fun decode(raw: String): ToshibaAcAuxSavedState = try {
        require(raw.toByteArray(Charsets.UTF_8).size <= 8_192)
        AuxStrictJson(raw).validate()
        val tokenizer = JSONTokener(raw)
        val value = tokenizer.nextValue()
        require(value is JSONObject && tokenizer.nextClean() == '\u0000')
        require(value.keys().asSequence().toSet() == setOf("version", "timerSelection", "direction", "lastSentLabel"))
        require(value.get("version") is Int && value.getInt("version") == 1)
        val selection = value.getJSONObject("timerSelection")
        require(selection.keys().asSequence().toSet() == setOf("onMinutes", "offMinutes"))
        val direction = if (value.isNull("direction")) null else {
            require(value.get("direction") is String)
            ToshibaAcDirection.valueOf(value.getString("direction"))
        }
        val label = if (value.isNull("lastSentLabel")) null else {
            require(value.get("lastSentLabel") is String)
            value.getString("lastSentLabel").also(::validateLabel)
        }
        ToshibaAcAuxSavedState(ToshibaAcTimerSelection(minutes(selection, "onMinutes"), minutes(selection, "offMinutes")), direction, label)
    } catch (error: Exception) {
        throw IOException("保存した風向・予約の選択値を読み取れません。元の記録と登録済み信号は保持しています。", error)
    }

    private fun minutes(value: JSONObject, key: String): Int? = if (value.isNull(key)) null else {
        require(value.get(key) is Int)
        value.getInt(key)
    }

    private fun validateLabel(value: String?) {
        require(value == null || (value.isNotBlank() && value.length <= 300 && value.none { it < ' ' })) {
            "補助操作の送信履歴が不正です。"
        }
    }

    companion object {
        const val PREFERENCES_NAME = "lami_toshiba_ac_aux_states"
        private val lock = Any()
    }
}

/** Reject non-JSON extensions and duplicate keys consistently on Android and the JVM. */
private class AuxStrictJson(private val source: String) {
    private var index = 0
    fun validate() { value(0); whitespace(); require(index == source.length) }
    private fun value(depth: Int) {
        require(depth <= 4)
        whitespace()
        when (peek()) {
            '{' -> {
                index++; whitespace(); val keys = HashSet<String>()
                if (peek() == '}') { index++; return }
                while (true) {
                    whitespace(); val start = index; quoted()
                    require(keys.add(JSONTokener(source.substring(start, index)).nextValue() as String))
                    whitespace(); expect(':'); value(depth + 1); whitespace()
                    if (peek() == '}') { index++; break }; expect(',')
                }
            }
            '"' -> quoted()
            'n' -> { require(source.startsWith("null", index)); index += 4 }
            '-', in '0'..'9' -> {
                if (peek() == '-') index++
                require(peek() in '0'..'9')
                if (peek() == '0') index++ else while (peek() in '0'..'9') index++
                require(peek() !in '0'..'9' && peek() != '.' && peek() != 'e' && peek() != 'E')
            }
            else -> throw IllegalArgumentException("不正なJSONです。")
        }
    }
    private fun quoted() {
        expect('"')
        while (true) {
            val character = peek(); require(character != '\u0000' && character >= ' '); index++
            if (character == '"') return
            if (character == '\\') {
                val escaped = peek(); index++
                if (escaped == 'u') repeat(4) { require(peek() in "0123456789abcdefABCDEF"); index++ }
                else require(escaped in "\"\\/bfnrt")
            }
        }
    }
    private fun whitespace() { while (peek() in " \t\r\n" && index < source.length) index++ }
    private fun peek(): Char = source.getOrNull(index) ?: '\u0000'
    private fun expect(character: Char) { require(peek() == character); index++ }
}
