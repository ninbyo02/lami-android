package io.github.ninbyo02.lami.db.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import io.github.ninbyo02.lami.db.entity.Message
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.Flow

internal const val CHAT_HISTORY_PREVIEW_LENGTH = 8_192
private const val CHAT_HISTORY_BODY_CHUNK_BYTES = 256 * 1024

private const val MESSAGE_COLUMNS = """
    messageID, chatId, isSendbyMe,
    attachmentUriString, attachmentUriStringsJson, completionTokens, generationTimeMs, generationDurationNs,
    evalDurationNs, loadDurationNs, promptEvalDurationNs, modelName, inputTokens, totalTokens, tokensPerSecond,
    charsPerSecond, tokenCountMode, inferenceNotes, inferenceTimeSec, decodeDurationMs, totalDurationMs,
    finishReason, localSourceSummary, timeToFirstTokenMs, imageInputCount, createdAtEpochMs, status,
    errorCode, updatedAtEpochMs, localWeatherMemory
"""
private const val MESSAGE_BODY_BYTES = "length(CAST(message AS BLOB))"
private const val BOUNDED_MESSAGE_COLUMNS = """
    $MESSAGE_COLUMNS, codexHtmlManifest, NULL AS originalResponse,
    CASE WHEN $MESSAGE_BODY_BYTES <= $CHAT_HISTORY_BODY_CHUNK_BYTES THEN message ELSE '' END AS message,
    $MESSAGE_BODY_BYTES AS bodyBytes
"""

private const val HISTORY_WHITESPACE =
    "char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288)"

internal fun Message.hasHistoryPreview() =
    !isSendbyMe && messageID > 0 && message.length > CHAT_HISTORY_PREVIEW_LENGTH

internal class ChatUnavailableException(val chatId: Int) : IllegalStateException(
    "チャットが見つかりません。入力内容を確認して、もう一度送信してください。",
)

@Dao
interface MessageDao {
    @Query("SELECT EXISTS(SELECT 1 FROM user_table WHERE chatId = :chatId)")
    suspend fun chatExists(chatId: Int): Boolean

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMessageRow(message: Message): Long

    @Transaction
    suspend fun insertMessageAndReturnId(message: Message): Long {
        // The parent lookup and write must share a transaction with cleanup/deletion.
        // A late callback for a removed chat must never recreate that chat or target another one.
        if (!chatExists(message.chatId)) throw ChatUnavailableException(message.chatId)
        return insertMessageRow(message)
    }

    @Transaction
    suspend fun insertMessage(message: Message) {
        insertMessageAndReturnId(message)
    }

    @Transaction
    suspend fun insertCompletedTurn(prompt: Message, reply: Message): Long {
        insertMessage(prompt)
        return insertMessageAndReturnId(reply)
    }

    @Query("SELECT * FROM chat_table WHERE chatId = :chatId ORDER BY messageID ASC")
    fun getAllMessages(chatId: Int): Flow<List<Message>>

    @Query(
        """
        SELECT $MESSAGE_COLUMNS, codexHtmlManifest, NULL AS originalResponse,
            CASE WHEN isSendbyMe = 1 THEN message ELSE substr(message, 1, $CHAT_HISTORY_PREVIEW_LENGTH + 1) END AS message
        FROM chat_table WHERE chatId = :chatId ORDER BY messageID ASC
        """
    )
    fun observeHistoryPreviews(chatId: Int): Flow<List<Message>>

    @Query("SELECT substr(CAST(message AS BLOB), :offset, :length) FROM chat_table WHERE messageID = :messageId")
    suspend fun readHistoryBodyChunk(messageId: Int, offset: Long, length: Int): ByteArray?

    @Transaction
    suspend fun readHistoryBody(messageId: Int): String? = readMessageBody(messageId, Long.MAX_VALUE)

    @Query("SELECT substr(CAST(originalResponse AS BLOB), :offset, :length) FROM chat_table WHERE messageID = :messageId")
    suspend fun readOriginalResponseChunk(messageId: Int, offset: Long, length: Int): ByteArray?

    private suspend fun readMessageBody(messageId: Int, maxBytes: Long): String? =
        readChunkedText(messageId, maxBytes, ::readHistoryBodyChunk)

    private suspend fun readChunkedText(
        messageId: Int,
        maxBytes: Long,
        readChunk: suspend (Int, Long, Int) -> ByteArray?,
    ): String? {
        val firstLength = minOf(maxBytes, CHAT_HISTORY_BODY_CHUNK_BYTES.toLong()).toInt()
        val first = readChunk(messageId, 1, firstLength) ?: return null
        if (first.size < firstLength || first.size.toLong() == maxBytes) return first.toString(Charsets.UTF_8)
        val bytes = ByteArrayOutputStream(first.size * 2)
        bytes.write(first)
        var read = first.size.toLong()
        while (read < maxBytes) {
            val length = minOf(maxBytes - read, CHAT_HISTORY_BODY_CHUNK_BYTES.toLong()).toInt()
            val chunk = readChunk(messageId, read + 1, length) ?: return null
            bytes.write(chunk)
            read += chunk.size
            if (chunk.size < length) break
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    @Query(
        """
        SELECT $MESSAGE_COLUMNS, NULL AS codexHtmlManifest, NULL AS originalResponse,
            CASE WHEN $MESSAGE_BODY_BYTES <= min(:maxBodyBytes, $CHAT_HISTORY_BODY_CHUNK_BYTES)
                THEN message ELSE '' END AS message,
            $MESSAGE_BODY_BYTES AS bodyBytes
        FROM (
            SELECT * FROM chat_table
            WHERE chatId = :chatId AND trim(message, $HISTORY_WHITESPACE) != ''
              AND (isSendbyMe = 1 OR (status = 'COMPLETED' AND instr(coalesce(localSourceSummary, ''), :calendarPrefix) != 1))
            ORDER BY messageID DESC LIMIT :limit
        ) ORDER BY messageID ASC
        """
    )
    suspend fun getRecentModelMessageRows(chatId: Int, limit: Int, calendarPrefix: String, maxBodyBytes: Long): List<ChatMessageRow>

    @Transaction
    suspend fun getRecentModelMessages(
        chatId: Int,
        limit: Int,
        calendarPrefix: String,
        maxBodyBytes: Long = Long.MAX_VALUE,
    ): List<Message> = getRecentModelMessageRows(chatId, limit, calendarPrefix, maxBodyBytes)
        .mapNotNull { hydrateMessage(it, maxBodyBytes) }

    @Query("SELECT $BOUNDED_MESSAGE_COLUMNS FROM chat_table WHERE messageID = :messageId LIMIT 1")
    suspend fun getMessageRowById(messageId: Int): ChatMessageRow?

    @Transaction
    suspend fun getMessageById(messageId: Int): Message? =
        getMessageRowById(messageId)?.let { row ->
            // Raw responses may exceed the cursor-window limit. Load them only for explicit reads.
            hydrateMessage(row)?.copy(
                originalResponse = readChunkedText(messageId, Long.MAX_VALUE, ::readOriginalResponseChunk),
            )
        }

    private suspend fun hydrateMessage(row: ChatMessageRow, maxBodyBytes: Long = Long.MAX_VALUE): Message? {
        if (row.bodyBytes <= minOf(maxBodyBytes, CHAT_HISTORY_BODY_CHUNK_BYTES.toLong())) return row.record
        val body = readMessageBody(row.record.messageID, minOf(maxBodyBytes, row.bodyBytes)) ?: return null
        return row.record.copy(message = body)
    }

    @Update
    suspend fun updateMessage(message: Message)

    @Query(
        """
        UPDATE chat_table
        SET status = :newStatus,
            errorCode = :errorCode,
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE messageID = :messageId
          AND isSendbyMe = 0
          AND status IN (:expectedStatuses)
        """
    )
    suspend fun transitionAssistantMessageStatus(
        messageId: Int,
        expectedStatuses: List<String>,
        newStatus: String,
        errorCode: String?,
        updatedAtEpochMs: Long,
    ): Int

    @Query(
        """
        UPDATE chat_table
        SET message = :message,
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE messageID = :messageId
          AND isSendbyMe = 0
          AND status = :expectedStatus
        """
    )
    suspend fun updateAssistantMessageContentIfStatus(
        messageId: Int,
        expectedStatus: String,
        message: String,
        updatedAtEpochMs: Long,
    ): Int

    @Query(
        """
        UPDATE chat_table
        SET message = :message,
            originalResponse = :originalResponse,
            status = 'COMPLETED',
            errorCode = NULL,
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE messageID = :messageId
          AND isSendbyMe = 0
          AND status IN ('PENDING', 'GENERATING')
        """
    )
    suspend fun completeInFlightAssistantMessage(
        messageId: Int,
        message: String,
        updatedAtEpochMs: Long,
        originalResponse: String? = null,
    ): Int

    @Query(
        """
        UPDATE chat_table
        SET message = COALESCE(:message, message),
            status = 'FAILED',
            errorCode = :errorCode,
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE messageID = :messageId
          AND isSendbyMe = 0
          AND status IN ('PENDING', 'GENERATING')
        """
    )
    suspend fun failInFlightAssistantMessage(
        messageId: Int,
        message: String?,
        errorCode: String,
        updatedAtEpochMs: Long,
    ): Int

    @Query(
        """
        UPDATE chat_table
        SET status = 'INTERRUPTED',
            errorCode = 'PROCESS_INTERRUPTED',
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE isSendbyMe = 0
          AND status IN ('PENDING', 'GENERATING')
          AND updatedAtEpochMs < :processStartedAtEpochMs
        """
    )
    suspend fun interruptInFlightAssistantMessagesAfterRestart(
        processStartedAtEpochMs: Long,
        updatedAtEpochMs: Long,
    ): Int


    @Query("SELECT COUNT(*) FROM chat_table WHERE chatId = :chatId")
    suspend fun countMessages(chatId: Int): Int

    @Query("SELECT $BOUNDED_MESSAGE_COLUMNS FROM chat_table WHERE chatId = :chatId AND (:userOnly = 0 OR isSendbyMe = 1) AND TRIM(message) != '' ORDER BY messageID ASC LIMIT 1")
    suspend fun getFirstMessageRow(chatId: Int, userOnly: Boolean): ChatMessageRow?

    @Transaction
    suspend fun getFirstUserMessage(chatId: Int): Message? =
        getFirstMessageRow(chatId, userOnly = true)?.let { hydrateMessage(it) }

    @Transaction
    suspend fun getFirstNonEmptyMessage(chatId: Int): Message? =
        getFirstMessageRow(chatId, userOnly = false)?.let { hydrateMessage(it) }

    @Query(
        """
        SELECT m.chatId AS chatId, substr(ltrim(m.message, $HISTORY_WHITESPACE), 1, 256) AS message, m.isSendbyMe AS isSendbyMe
        FROM chat_table AS m
        INNER JOIN (
            SELECT chatId, MAX(messageID) AS latestMessageId
            FROM chat_table
            WHERE chatId IN (:chatIds)
            GROUP BY chatId
        ) AS latest
        ON m.chatId = latest.chatId AND m.messageID = latest.latestMessageId
        """
    )
    suspend fun getLatestMessagesByChatIds(chatIds: List<Int>): List<ChatLatestMessage>

    @Delete
    suspend fun deleteMessage(message: Message)
}

data class ChatMessageRow(@Embedded val record: Message, val bodyBytes: Long)

data class ChatLatestMessage(
    val chatId: Int,
    val message: String,
    val isSendbyMe: Boolean = true,
)
