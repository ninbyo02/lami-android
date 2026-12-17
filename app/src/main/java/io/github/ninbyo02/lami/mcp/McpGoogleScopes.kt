package io.github.ninbyo02.lami.mcp

/** Request only scopes for the selected service and access mode; never aggregate all Workspace scopes. */
internal fun McpService.googleScopes(allowWrites: Boolean): Set<String> {
    val names = when (this) {
        McpService.CUSTOM -> emptySet()
        McpService.DRIVE -> if (allowWrites) setOf("drive.file") else setOf("drive.readonly")
        McpService.DOCS -> setOf(if (allowWrites) "documents" else "documents.readonly")
        McpService.SHEETS -> setOf(if (allowWrites) "spreadsheets" else "spreadsheets.readonly")
        McpService.CALENDAR -> if (allowWrites) setOf("calendar.events", "calendar.calendarlist.readonly") else setOf("calendar.events.readonly", "calendar.calendarlist.readonly")
    }
    return names.mapTo(linkedSetOf()) { "https://www.googleapis.com/auth/$it" }
}
