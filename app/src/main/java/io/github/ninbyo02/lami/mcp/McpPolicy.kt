package io.github.ninbyo02.lami.mcp

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Google self-mode is an official, deliberately limited toolset, not a REST fallback. */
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

internal class McpEndpoint private constructor(val service: McpService, val url: HttpUrl) {
    companion object {
        fun create(service: McpService, customUrl: String = ""): McpEndpoint {
            val url = (service.host?.let { "https://$it/mcp/v1self" } ?: customUrl.trim())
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
            return McpEndpoint(service, url)
        }
    }
}

internal class McpFailure(message: String) : Exception(message)

internal fun parseMcpObject(text: String): JsonObject {
    if (text.length > 32_768) throw McpFailure("入力 JSON が大きすぎます。")
    return try {
        JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject
            ?: throw McpFailure("JSON オブジェクトを入力してください。")
    } catch (_: Exception) {
        throw McpFailure("JSON オブジェクトを入力してください。")
    }
}
