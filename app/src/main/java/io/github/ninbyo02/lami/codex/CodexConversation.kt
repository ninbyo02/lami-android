package io.github.ninbyo02.lami.codex

import android.content.Context
import android.provider.Settings
import io.github.ninbyo02.lami.db.entity.CodexConversationRecord
import java.security.MessageDigest
import org.json.JSONObject

internal const val CODEX_CONVERSATION_HEADER = "X-LAMI-Conversation"
internal const val CODEX_LEGACY_CHAT_KEY_HEADER = "X-LAMI-Legacy-Chat-Key"

internal class CodexConversation(
    token: String,
    readLegacyId: (() -> String)? = null,
) {
    val id: String = "lami-chat-v2:$token"

    // The old identifier is used locally only, to match keys the bridge already stored.
    private val legacyId: String? by lazy { readLegacyId?.invoke() }
    val legacyChatKey: String? by lazy { legacyId?.let(::sha256) }

    fun legacySessionKey(threadSuffix: String, keySuffix: String): String? = legacyId?.let { oldId ->
        sha256("[\"local-v1\", ${JSONObject.quote(oldId + threadSuffix)}$keySuffix")
    }

    companion object {
        fun from(record: CodexConversationRecord, context: Context?): CodexConversation {
            val application = context?.applicationContext?.takeIf { record.hasLegacyId }
            return CodexConversation(record.token, application?.let { app ->
                { "lami:${Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)}:${record.chatId}" }
            })
        }
    }
}

private fun sha256(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
