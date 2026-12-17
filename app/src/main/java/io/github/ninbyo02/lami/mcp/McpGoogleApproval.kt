package io.github.ninbyo02.lami.mcp

import com.google.gson.JsonObject

internal const val MCP_STATELESS_PROTOCOL = "2026-07-28"

internal enum class McpGoogleDecision { ALLOW_ONCE, DENY_ONCE, CANCEL }

internal data class McpGoogleReview(val message: String, val question: String, val canAllow: Boolean, val canDeny: Boolean)

internal class McpGoogleChallenge private constructor(
    val review: McpGoogleReview,
    private val state: String,
) {
    fun resume(original: JsonObject, decision: McpGoogleDecision): JsonObject = original.deepCopy().apply {
        addProperty("requestState", state)
        add("inputResponses", JsonObject().apply {
            add("approval_choice", JsonObject().apply {
                val permitted = when (decision) {
                    McpGoogleDecision.ALLOW_ONCE -> review.canAllow
                    McpGoogleDecision.DENY_ONCE -> review.canDeny
                    McpGoogleDecision.CANCEL -> false
                }
                addProperty("action", if (permitted) "accept" else "cancel")
                if (permitted) add("content", JsonObject().apply {
                    addProperty("approval_choice", decision.name)
                })
            })
        })
    }

    companion object {
        fun parse(result: JsonObject): McpGoogleChallenge {
            fun invalid(): Nothing = throw McpFailure("Google MCP の承認形式に対応していません。操作を中止します。")
            val state = result.string("requestState")?.takeIf { it.isNotEmpty() && it.length <= 65_536 } ?: invalid()
            val requests = result.getAsJsonObject("inputRequests") ?: invalid()
            if (requests.keySet() != setOf("approval_choice")) invalid()
            val request = requests.getAsJsonObject("approval_choice") ?: invalid()
            if (request.string("method") != "elicitation/create") invalid()
            val params = request.getAsJsonObject("params") ?: invalid()
            if (params.string("mode") != "form") invalid()
            val message = params.string("message")?.takeIf { it.isNotBlank() && it.length <= 16_384 } ?: invalid()
            val schema = params.getAsJsonObject("requestedSchema") ?: invalid()
            if (schema.string("type") != "object") invalid()
            val required = schema.getAsJsonArray("required") ?: invalid()
            if (required.size() != 1 || required[0].takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString != "approval_choice") invalid()
            val properties = schema.getAsJsonObject("properties") ?: invalid()
            if (properties.keySet() != setOf("approval_choice")) invalid()
            val choice = properties.getAsJsonObject("approval_choice") ?: invalid()
            if (choice.string("type") != "string") invalid()
            val values = choice.getAsJsonArray("enum") ?: invalid()
            val options = values.map { it.takeIf { element -> element.isJsonPrimitive && element.asJsonPrimitive.isString }?.asString ?: invalid() }
            if (options.size != options.toSet().size || "ALLOW_ONCE" !in options || options.size > 16) invalid()
            return McpGoogleChallenge(
                McpGoogleReview(message, choice.string("title").orEmpty().take(1_024), true, "DENY_ONCE" in options),
                state,
            )
        }
    }
}

internal fun mcpStatelessMeta(googleApproval: Boolean) = JsonObject().apply {
    addProperty("io.modelcontextprotocol/protocolVersion", MCP_STATELESS_PROTOCOL)
    add("io.modelcontextprotocol/clientInfo", JsonObject().apply {
        addProperty("name", "LAMI")
        addProperty("version", "1.0")
    })
    add("io.modelcontextprotocol/clientCapabilities", JsonObject().apply {
        if (googleApproval) add("elicitation", JsonObject().apply { add("form", JsonObject()) })
    })
}
