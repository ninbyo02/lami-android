package io.github.ninbyo02.lami.ui.screens.home

internal enum class RemoteControlPlannerFailureCategory {
    BACKEND_UNAVAILABLE, UNSUPPORTED_CONFIG, CONTEXT_LIMIT, TIMEOUT, INVALID_RESPONSE, INFERENCE_FAILURE,
}

/**
 * A deliberately small diagnostic boundary. Callers select fixed reason codes rather than
 * passing native/HTTP exception text, prompts, responses, paths or credentials to the UI.
 * The optional cause remains available to the caller's private diagnostics, never presentation.
 */
internal class RemoteControlPlannerException(
    val category: RemoteControlPlannerFailureCategory,
    backend: String? = null,
    safeReasonCode: String,
    cause: Throwable? = null,
) : Exception("Remote control planner failed", cause) {
    val backend: String? = backend?.takeIf { it.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}")) }
    val safeReasonCode: String = safeReasonCode.takeIf { it.matches(Regex("[a-z][a-z0-9_]{0,79}")) }
        ?: "planner_failure"
}

/**
 * Only a complete, single outer Markdown block is a supported transport wrapper. This is not
 * a search for JSON within prose. The returned text still requires the ordinary one-object,
 * no-trailing-content parser and the same schema/authorization checks before any write.
 */
internal fun normalizeRemoteControlPlannerJson(raw: String): String {
    require(raw.length <= 16_384)
    val value = raw.trim(' ', '\t', '\r', '\n')
    if (!value.startsWith("```")) return value
    val lines = value.split('\n').map { it.removeSuffix("\r") }
    require(lines.size >= 3 && lines.first() in listOf("```json", "```") && lines.last() == "```")
    val contents = lines.subList(1, lines.lastIndex).joinToString("\n").trim(' ', '\t', '\r', '\n')
    require(contents.isNotEmpty() && !contents.contains("```"))
    return contents
}
