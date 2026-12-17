package io.github.ninbyo02.lami.db.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.TitleSource
import kotlinx.coroutines.flow.Flow

@Dao
interface ChatDao {

    @Upsert
    suspend fun upsertChat(chat: Chat): Long

    @Transaction
    suspend fun insertChat(chat: Chat): Long {
        // Replacing a parent row would delete its messages through the foreign key.
        val inserted = upsertChat(chat)
        return if (inserted == -1L) chat.chatId.toLong() else inserted
    }

    @Query("SELECT * FROM user_table")
    fun getAllChats(): Flow<List<Chat>>

    @Query("SELECT * FROM user_table WHERE chatId = :chatId LIMIT 1")
    suspend fun getChatById(chatId: Int): Chat?

    @Query(
        """
        UPDATE user_table
        SET title = :title, titleSource = :newSource
        WHERE chatId = :chatId
          AND titleSource = :expectedSource
          AND (
              (:newSource = '${TitleSource.CODEX_HTML}' AND titleSource IN ('${TitleSource.TEMP}', '${TitleSource.AUTO}'))
              OR (:newSource != '${TitleSource.CODEX_HTML}' AND (TRIM(title) = '' OR LOWER(TRIM(title)) IN ('new chat', 'newchat')))
          )
        """
    )
    suspend fun updateChatTitle(chatId: Int, title: String, newSource: String, expectedSource: String): Int

    @Query(
        """
        DELETE FROM user_table
        WHERE chatId = :chatId
          AND titleSource = :expectedSource
          AND (TRIM(title) = '' OR LOWER(TRIM(title)) IN ('new chat', 'newchat'))
          AND NOT EXISTS (
              SELECT 1
              FROM chat_table
              WHERE chat_table.chatId = :chatId
          )
        """
    )
    suspend fun deleteChatIfStillEmptyTempPlaceholder(chatId: Int, expectedSource: String): Int

    @Query(
        """
        DELETE FROM user_table
        WHERE titleSource = :expectedSource
          AND (TRIM(title) = '' OR LOWER(TRIM(title)) IN ('new chat', 'newchat'))
          AND NOT EXISTS (
              SELECT 1
              FROM chat_table
              WHERE chat_table.chatId = user_table.chatId
          )
        """
    )
    suspend fun deleteEmptyTempPlaceholderChats(expectedSource: String): Int

    @Query("""
        INSERT INTO pending_chat_attachment_deletion (attachmentUriString, attachmentUriStringsJson)
        SELECT attachmentUriString, attachmentUriStringsJson FROM chat_table
        WHERE chatId = :chatId AND (attachmentUriString IS NOT NULL OR attachmentUriStringsJson IS NOT NULL)
    """)
    suspend fun enqueueChatAttachments(chatId: Int)

    @Delete
    suspend fun deleteChatRow(chat: Chat)

    @Transaction
    suspend fun deleteChat(chat: Chat) {
        enqueueChatAttachments(chat.chatId)
        deleteChatRow(chat)
    }
}
