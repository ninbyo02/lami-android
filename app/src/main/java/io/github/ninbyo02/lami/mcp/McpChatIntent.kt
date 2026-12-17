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
