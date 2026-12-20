package io.github.ninbyo02.lami.codex

import org.json.JSONArray
import org.json.JSONObject

internal data class CodexHtmlArtifact(val id: String, val path: String, val version: Long) {
    val fileName: String get() = path.substringAfterLast('/')
}

internal data class CodexHtmlMessage(val bridgeUrl: String, val artifacts: List<CodexHtmlArtifact>) {
    companion object {
        fun encode(bridgeUrl: String, artifacts: JSONArray?): String? {
            if (readArtifacts(artifacts).isEmpty()) return null
            return JSONObject().put("bridge", bridgeUrl).put("artifacts", artifacts).toString()
        }

        fun decode(value: String?): CodexHtmlMessage? {
            if (value == null) return null
            return runCatching {
                val json = JSONObject(value)
                val bridge = json.optString("bridge")
                val artifacts = readArtifacts(json.optJSONArray("artifacts"))
                if (bridge.isNotBlank() && artifacts.isNotEmpty()) CodexHtmlMessage(bridge, artifacts) else null
            }.getOrNull()
        }

        private val artifactId = Regex("[0-9a-f]{32}")

        private fun readArtifacts(json: JSONArray?): List<CodexHtmlArtifact> {
            if (json == null) return emptyList()
            return (0 until minOf(json.length(), 64)).mapNotNull { index ->
                val item = json.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id")
                val path = item.optString("path")
                val version = item.optLong("version")
                val fileName = path.substringAfterLast('/')
                if (!artifactId.matches(id) || version <= 0 || path.any { it == '\\' || it.isISOControl() } ||
                    fileName.substringBeforeLast('.', "").isBlank() ||
                    fileName.substringAfterLast('.').lowercase() !in setOf("html", "htm")
                ) return@mapNotNull null
                CodexHtmlArtifact(id, path, version)
            }.distinctBy(CodexHtmlArtifact::id)
        }
    }
}
