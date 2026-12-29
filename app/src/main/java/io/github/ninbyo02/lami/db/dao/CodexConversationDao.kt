package io.github.ninbyo02.lami.db.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import io.github.ninbyo02.lami.db.entity.CodexConversationRecord
import java.util.UUID

@Dao
interface CodexConversationDao {
    @Query("SELECT * FROM codex_conversation WHERE chatId = :chatId")
    suspend fun find(chatId: Int): CodexConversationRecord?

    @Query("""
        INSERT OR IGNORE INTO codex_conversation (chatId, token, hasLegacyId)
        SELECT chatId, :token, 0 FROM user_table WHERE chatId = :chatId
    """)
    suspend fun insert(chatId: Int, token: String)

    @Transaction
    suspend fun getOrCreate(chatId: Int): CodexConversationRecord? {
        find(chatId)?.let { return it }
        insert(chatId, UUID.randomUUID().toString())
        return find(chatId)
    }
}
