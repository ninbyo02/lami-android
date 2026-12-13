package io.github.ninbyo02.lami.infrared

import android.content.Context
import android.content.SharedPreferences
import io.github.ninbyo02.remotest.RemoLocalClient
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException

enum class InfraredTransmitSource { PHONE, NATURE_REMO }

/** App-wide output selection. It never changes a registered appliance or its learned waveform. */
data class InfraredTransmitSettings(
    val source: InfraredTransmitSource = InfraredTransmitSource.PHONE,
    val remoHost: String = "",
)

/** A normalized destination, captured for one operation and checked again before emission. */
data class InfraredTransmitSnapshot(
    val source: InfraredTransmitSource = InfraredTransmitSource.PHONE,
    val remoEndpoint: String? = null,
) {
    init {
        require(source != InfraredTransmitSource.PHONE || remoEndpoint == null)
        require(remoEndpoint == null || (remoEndpoint.endsWith("/messages") &&
            normalizeRemoEndpoint(remoEndpoint.removeSuffix("/messages")) == remoEndpoint)) {
            "Remoの送信先が不正です。"
        }
    }
}

/** Resolves syntax only; this function never connects to the network. */
fun normalizeRemoEndpoint(host: String): String = RemoLocalClient(host).endpoint

fun infraredTransmitSnapshot(settings: InfraredTransmitSettings): InfraredTransmitSnapshot =
    if (settings.source == InfraredTransmitSource.PHONE) InfraredTransmitSnapshot()
    else InfraredTransmitSnapshot(settings.source, settings.remoHost.takeIf { it.isNotBlank() }?.let(::normalizeRemoEndpoint))

/** Isolated preferences; an absent record defaults to PHONE without writing or migration. */
class InfraredTransmitSettingsStore(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE))

    fun load(): InfraredTransmitSettings = synchronized(lock) { readRaw()?.let(::decode) ?: InfraredTransmitSettings() }

    fun save(settings: InfraredTransmitSettings, expected: InfraredTransmitSettings? = null) = synchronized(lock) {
        val before = readRaw()
        val current = before?.let(::decode) ?: InfraredTransmitSettings()
        if (expected != null && current != expected) throw IOException("送信元の設定が変更されました。設定を開き直してください。")
        val host = normalizedHost(settings.remoHost)
        val after = JSONObject().put("version", 1).put("source", settings.source.name).put("remoHost", host).toString()
        if (before != after) {
            if (readRaw() != before) throw IOException("送信元の設定が変更されました。設定を開き直してください。")
            val success = try { writeRaw(after) } catch (error: RuntimeException) {
                restore(before)
                throw IOException("送信元の設定を保存できませんでした。元の設定を保持しています。", error)
            }
            if (!success) {
                restore(before)
                throw IOException("送信元の設定を保存できませんでした。元の設定を保持しています。")
            }
        }
    }

    private fun readRaw(): String? = try { preferences.getString(STORAGE_KEY, null) }
        catch (error: ClassCastException) { throw IOException("送信元の設定を読み取れません。保存内容は保持しています。", error) }

    private fun writeRaw(value: String?): Boolean = preferences.edit().let {
        if (value == null) it.remove(STORAGE_KEY) else it.putString(STORAGE_KEY, value)
        it.commit()
    }

    private fun restore(before: String?) {
        if (!writeRaw(before)) throw IOException("元の送信元設定を復元できませんでした。保存領域を確認してください。")
    }

    private fun normalizedHost(host: String): String {
        require(host.length <= 1024) { "Remoの接続先が長すぎます。" }
        return if (host.isBlank()) "" else normalizeRemoEndpoint(host).removeSuffix("/messages")
    }

    private fun decode(raw: String): InfraredTransmitSettings = try {
        require(raw.toByteArray(Charsets.UTF_8).size <= 4096)
        TransmitSettingsStrictJson(raw).validate()
        val tokenizer = JSONTokener(raw)
        val root = tokenizer.nextValue()
        require(root is JSONObject && tokenizer.nextClean() == '\u0000')
        require(root.keys().asSequence().toSet() == setOf("version", "source", "remoHost"))
        require(root.get("version") is Int && root.getInt("version") == 1)
        require(root.get("source") is String && root.get("remoHost") is String)
        InfraredTransmitSettings(InfraredTransmitSource.valueOf(root.getString("source")), normalizedHost(root.getString("remoHost")))
    } catch (error: Exception) {
        throw IOException("送信元の設定を読み取れません。設定を確認してください。登録済みの機器・信号は保持しています。", error)
    }

    companion object {
        const val PREFERENCES_NAME = "lami_infrared_transmit"
        const val STORAGE_KEY = "settings"
        private val lock = Any()
    }
}

/** A bounded flat JSON object; reject Android JSONTokener's extensions and decoded duplicate keys. */
private class TransmitSettingsStrictJson(private val source: String) {
    private var index = 0
    fun validate() {
        whitespace(); expect('{'); whitespace(); val keys = HashSet<String>()
        if (peek() != '}') while (true) {
            whitespace(); val start = index; quoted()
            require(keys.add(JSONTokener(source.substring(start, index)).nextValue() as String))
            whitespace(); expect(':'); whitespace()
            if (peek() == '"') quoted() else { expect('1'); require(peek() !in ".eE0123456789") }
            whitespace(); if (peek() == '}') break; expect(',')
        }
        expect('}'); whitespace(); require(index == source.length)
    }
    private fun quoted() {
        expect('"')
        while (true) {
            val next = peek(); require(next >= ' ' && next != '\u0000'); index++
            if (next == '"') return
            if (next == '\\') {
                val escaped = peek(); index++
                if (escaped == 'u') repeat(4) { require(peek() in "0123456789abcdefABCDEF"); index++ }
                else require(escaped in "\"\\/bfnrt")
            }
        }
    }
    private fun whitespace() { while (index < source.length && peek() in " \t\r\n") index++ }
    private fun peek(): Char = source.getOrNull(index) ?: '\u0000'
    private fun expect(value: Char) { require(peek() == value); index++ }
}
