package io.github.ninbyo02.lami.codex

import android.content.Context
import android.provider.Settings
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun codexConversationId(context: Context, chatId: Int?): String =
    "lami:${Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)}:$chatId"

internal data class CodexHtmlVersion(val number: Long, val createdAt: Long, val restoredFrom: Long?)
internal data class CodexHtmlSource(val version: Long, val source: String)

internal data class CodexHtmlFile(
    val client: CodexHtmlClient,
    val bridgeUrl: String,
    val artifact: CodexHtmlArtifact,
)

internal class CodexHtmlClient(
    private val settings: SettingsPreferences,
    private val conversation: String,
) {
    suspend fun history(bridgeUrl: String, artifact: CodexHtmlArtifact): List<CodexHtmlVersion> {
        val versions = request(bridgeUrl, artifact).getJSONArray("versions")
        return List(versions.length()) { index ->
            val item = versions.getJSONObject(index)
            CodexHtmlVersion(
                number = item.getLong("version"),
                createdAt = item.getLong("created_at"),
                restoredFrom = item.optLong("restored_from").takeIf { it > 0 },
            )
        }
    }

    suspend fun source(bridgeUrl: String, artifact: CodexHtmlArtifact, version: Long? = null): CodexHtmlSource {
        val result = request(bridgeUrl, artifact, "/${version ?: "latest"}")
        return CodexHtmlSource(result.getLong("version"), result.getString("source"))
    }

    suspend fun restore(
        bridgeUrl: String,
        artifact: CodexHtmlArtifact,
        version: Long,
        expectedVersion: Long,
    ): Long = request(
        bridgeUrl,
        artifact,
        "/restore",
        JSONObject().put("version", version).put("expected_version", expectedVersion),
    ).getLong("version")

    private suspend fun request(
        bridgeUrl: String,
        artifact: CodexHtmlArtifact,
        suffix: String = "",
        payload: JSONObject? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val config = settings.codexConnectionForBridge(bridgeUrl)
            ?: throw IOException("このHTMLを作ったPCの接続先と接続キーを登録してください。")
        val endpoint = URL("${config.baseUrl}html-artifacts/${artifact.id}$suffix")
        val connection = endpoint.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Authorization", "Bearer ${config.defaultApiKey}")
            connection.setRequestProperty("X-LAMI-Conversation", conversation)
            if (payload != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val bytes = payload.toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) {
                val error = connection.errorStream?.bufferedReader()?.use { it.readText() }
                val message = runCatching { JSONObject(error.orEmpty()).getJSONObject("error").getString("message") }
                    .getOrNull()
                throw IOException(message ?: "PCのHTML履歴を取得できませんでした（HTTP $status）。")
            }
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        } finally {
            connection.disconnect()
        }
    }
}
