package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.util.ChatAttachmentAudioPreparer
import java.io.File

internal enum class LocalConversationRole {
    USER,
    MODEL,
}

internal data class LocalConversationTurn(
    val role: LocalConversationRole,
    val text: String,
    val imageFilePaths: List<String> = emptyList(),
    val audioFilePath: String? = null,
)

internal fun Message.localConversationAudioFilePath(): String? =
    chatAttachmentUris().firstNotNullOfOrNull { uri ->
        if (uri.scheme != "file") return@firstNotNullOfOrNull null
        val file = uri.path?.let(::File) ?: return@firstNotNullOfOrNull null
        // Keep missing prepared files so LiteRT-LM can report the failed replay.
        file.takeIf { it.isAbsolute && ChatAttachmentAudioPreparer.isPreparedFile(it) }?.absolutePath
    }

internal object LocalConversationHistoryPolicy {
    const val MAX_HISTORY_MESSAGES = 12
    private const val MAX_NPU_CONTEXT_CHARS = 4_000

    fun bounded(initialTurns: List<LocalConversationTurn>): List<LocalConversationTurn> =
        initialTurns
            .mapNotNull { turn ->
                val text = NpuImageInputPolicy.effectivePrompt(
                    turn.text,
                    hasImages = turn.imageFilePaths.isNotEmpty(),
                    hasAudio = turn.audioFilePath != null,
                )
                text.takeIf(String::isNotBlank)?.let { turn.copy(text = it) }
            }
            .takeLast(MAX_HISTORY_MESSAGES)

    fun npuContext(initialTurns: List<LocalConversationTurn>): String =
        bounded(initialTurns)
            .joinToString("\n") { turn ->
                val label = if (turn.role == LocalConversationRole.USER) "ユーザー" else "アシスタント"
                "$label: ${turn.text}"
            }
            .takeLast(MAX_NPU_CONTEXT_CHARS)
}
