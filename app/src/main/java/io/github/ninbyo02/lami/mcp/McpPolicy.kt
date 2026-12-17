package io.github.ninbyo02.lami.mcp

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.math.BigDecimal
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Google Workspace uses the official MCP endpoint and a deliberately limited toolset, not a REST fallback. */
internal enum class McpService(val label: String, val host: String?, val reads: Set<String>, val writes: Set<String>) {
    CUSTOM("その他の HTTPS MCP", null, emptySet(), emptySet()),
    DRIVE("Google Drive", "drivemcp.googleapis.com",
        setOf("search_files", "list_recent_files", "get_file_metadata", "read_file_content"),
        setOf("create_file")),
    DOCS("Google Docs", "docsmcp.googleapis.com", setOf("read_doc"), setOf("update_doc")),
    SHEETS("Google Sheets", "sheetsmcp.googleapis.com", setOf("get_spreadsheet", "get_values"), setOf("update_values")),
    CALENDAR("Google Calendar", "calendarmcp.googleapis.com", setOf("list_calendars", "list_events", "get_event", "search_events"),
        setOf("create_event"));

    val isGoogle get() = host != null

    fun effect(name: String): McpEffect? = when {
        !isGoogle -> McpEffect.UNVERIFIED
        name in reads -> McpEffect.READ
        name in writes -> McpEffect.WRITE
        else -> null
    }
}

internal enum class McpEffect { READ, WRITE, UNVERIFIED }

internal class McpEndpoint private constructor(val service: McpService, val url: HttpUrl, val allowWrites: Boolean, val stateless: Boolean) {
    companion object {
        fun create(service: McpService, customUrl: String = "", allowWrites: Boolean = true, customStateless: Boolean = false): McpEndpoint {
            val url = (service.host?.let { "https://$it/mcp/v1" } ?: customUrl.trim())
                .toHttpUrlOrNull() ?: throw McpFailure("HTTPS MCP の URL を確認してください。")
            if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.query != null || url.fragment != null) {
                throw McpFailure("HTTPS、認証情報・クエリ・フラグメントなしの URL が必要です。")
            }
            if (!service.isGoogle) {
                // Never route Workspace through a user-entered Google REST or alternate Google URL.
                val host = url.host.trimEnd('.')
                if (host == "googleapis.com" || host.endsWith(".googleapis.com") ||
                    host == "google.com" || host.endsWith(".google.com") ||
                    host == "googleusercontent.com" || host.endsWith(".googleusercontent.com")) {
                    throw McpFailure("Google Workspace は専用の公式 MCP 接続先を選択してください。")
                }
            }
            return McpEndpoint(service, url, allowWrites, service.isGoogle || customStateless)
        }
    }
}

internal class McpFailure(message: String) : Exception(message)

/** Strict bounded JSON, compatible with the existing Gson dependency. Reject ambiguous duplicate keys. */
internal fun parseMcpJsonObject(text: String): JsonObject {
    try {
        return JsonReader(StringReader(text)).use { reader ->
            reader.isLenient = false
            var nodes = 0
            fun read(depth: Int): JsonElement {
                if (depth > 64 || ++nodes > 32_768) throw McpFailure("JSON の構造が大きすぎます。")
                return when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> JsonObject().apply {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            val name = reader.nextName()
                            if (has(name)) throw McpFailure("JSON のキーが重複しています。")
                            add(name, read(depth + 1))
                        }
                        reader.endObject()
                    }
                    JsonToken.BEGIN_ARRAY -> JsonArray().apply {
                        reader.beginArray()
                        while (reader.hasNext()) add(read(depth + 1))
                        reader.endArray()
                    }
                    JsonToken.STRING -> JsonPrimitive(reader.nextString())
                    JsonToken.NUMBER -> JsonPrimitive(BigDecimal(reader.nextString()))
                    JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
                    JsonToken.NULL -> { reader.nextNull(); JsonNull.INSTANCE }
                    else -> throw McpFailure("JSON の構造が不正です。")
                }
            }
            val value = read(0)
            if (reader.peek() != JsonToken.END_DOCUMENT || !value.isJsonObject) {
                throw McpFailure("JSON オブジェクトを指定してください。")
            }
            value.asJsonObject
        }
    } catch (failure: McpFailure) {
        throw failure
    } catch (_: Exception) {
        throw McpFailure("JSON オブジェクトが不正です。")
    }
}

internal fun parseMcpObject(text: String): JsonObject {
    if (text.length > 32_768) throw McpFailure("入力 JSON が大きすぎます。")
    return parseMcpJsonObject(text)
}
