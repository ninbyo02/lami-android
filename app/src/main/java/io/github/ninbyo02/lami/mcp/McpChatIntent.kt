package io.github.ninbyo02.lami.mcp

/**
 * Explicit foreground routing only. The user chooses the tool and arguments on the secure
 * session screen. Never interpret tool results, model output, or arbitrary conversation as commands.
 */
internal fun mcpChatIntent(prompt: String): McpService? {
    val text = prompt.trim()
    val command = when {
        text.startsWith("/mcp ", ignoreCase = true) -> text.substring(5).trim()
        text.startsWith("MCPで", ignoreCase = true) -> text.substring(4).trim()
        else -> return null
    }
    val services = listOf(
        McpService.DRIVE to listOf("Google Drive", "Googleドライブ", "ドライブ"),
        McpService.DOCS to listOf("Google Docs", "Googleドキュメント", "ドキュメント"),
        McpService.SHEETS to listOf("Google Sheets", "Googleスプレッドシート", "スプレッドシート"),
        McpService.CALENDAR to listOf("Google Calendar", "Googleカレンダー", "カレンダー"),
        McpService.CUSTOM to listOf("その他", "custom"),
    )
    return services.firstOrNull { (_, aliases) -> aliases.any { command.startsWith(it, ignoreCase = true) } }?.first
}

/** Bounded deterministic suggestions; these are never dispatched without the normal review. */
internal data class McpChatDraft(val service: McpService, val toolName: String? = null, val arguments: String = "{}")

internal fun mcpChatDraft(prompt: String, today: java.time.LocalDate = java.time.LocalDate.now()): McpChatDraft? {
    val service = mcpChatIntent(prompt) ?: return null
    val text = prompt.trim()
    when (service) {
        McpService.DRIVE -> {
            val match = Regex("""「([^」\r\n]{1,200})」(?:を|の)?(?:検索|探して)(?:して)?[。！!]?$""").find(text)
            if (match != null) {
                val keyword = match.groupValues[1].replace("\\", "\\\\").replace("'", "\\'")
                val args = com.google.gson.JsonObject().apply {
                    addProperty("query", "title contains '$keyword' and trashed = false")
                    addProperty("pageSize", 10)
                    addProperty("excludeContentSnippets", true)
                }
                return McpChatDraft(service, "search_files", args.toString())
            }
        }
        McpService.CALENDAR -> {
            val match = Regex("""(今日|明日)の予定(?:を確認|を教えて|を見せて|を表示)(?:して)?[。！!]?$""").find(text)
            if (match != null) {
                val day = if (match.groupValues[1] == "明日") today.plusDays(1) else today
                val args = com.google.gson.JsonObject().apply {
                    addProperty("calendarId", "primary")
                    addProperty("startTime", "${day}T00:00:00")
                    addProperty("endTime", "${day.plusDays(1)}T00:00:00")
                    addProperty("pageSize", 10)
                    addProperty("orderBy", "startTime")
                }
                return McpChatDraft(service, "list_events", args.toString())
            }
        }
        else -> Unit
    }
    return McpChatDraft(service)
}
