package io.github.ninbyo02.lami.ui.screens.home

import android.database.sqlite.SQLiteException
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.ninbyo02.lami.db.dao.hasHistoryPreview
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.repository.ChatHistory
import io.github.ninbyo02.lami.viewmodels.OllamaViewModel

@Composable
internal fun rememberVisibleHistoryMessage(
    row: Message,
    transient: Boolean,
    recentBody: String?,
    viewModel: OllamaViewModel,
): Result<Message>? {
    if (transient || !row.hasHistoryPreview()) return Result.success(row)
    if (recentBody != null) return Result.success(remember(row, recentBody) { row.copy(message = recentBody) })

    var loaded by remember(row, viewModel) { mutableStateOf<Result<Message>?>(null) }
    LaunchedEffect(row, viewModel) {
        val full = readFullHistoryMessage(row, viewModel)
        loaded = if (full == null) {
            Result.failure(IllegalStateException("History message could not be read"))
        } else {
            Result.success(full)
        }
    }
    return loaded
}

@Composable
internal fun rememberLocalHistoryForInference(
    history: ChatHistory?,
    enabled: Boolean,
    viewModel: OllamaViewModel,
): List<Message>? {
    if (!enabled || history == null) return null
    val messages = history.rows
    val recent = remember(messages) {
        messages.modelChatHistory().asReversed().asSequence()
            .filter { row ->
                row.status == MessageStatus.COMPLETED &&
                    (row.message.isNotBlank() || row.isSendbyMe &&
                        (row.localConversationImageFilePaths().isNotEmpty() || row.localConversationAudioFilePath() != null))
            }
            .take(LocalConversationHistoryPolicy.MAX_HISTORY_MESSAGES)
            .toList()
            .asReversed()
    }
    if (recent.none { it.hasHistoryPreview() }) return recent

    val recentBodies = history.recentBodies
    var loaded by remember(recent, recentBodies, viewModel) { mutableStateOf<List<Message>?>(null) }
    LaunchedEffect(recent, recentBodies, viewModel) {
        loaded = recent.mapNotNull { row ->
            val body = recentBodies[row]
            when {
                body != null -> row.copy(message = body)
                row.hasHistoryPreview() -> readFullHistoryMessage(row, viewModel)
                else -> row
            }
        }
    }
    return loaded
}

private suspend fun readFullHistoryMessage(row: Message, viewModel: OllamaViewModel): Message? = try {
    viewModel.readHistoryBody(row.messageID)?.let { row.copy(message = it) }
} catch (_: SQLiteException) {
    null
}
