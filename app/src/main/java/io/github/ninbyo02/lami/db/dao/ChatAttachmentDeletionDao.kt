package io.github.ninbyo02.lami.db.dao

import androidx.room.Dao
import androidx.room.Query
import io.github.ninbyo02.lami.db.entity.ChatAttachmentReferences
import io.github.ninbyo02.lami.db.entity.PendingChatAttachmentDeletion
import kotlinx.coroutines.flow.Flow

@Dao
interface ChatAttachmentDeletionDao {
    @Query("SELECT EXISTS(SELECT 1 FROM pending_chat_attachment_deletion)")
    fun observePending(): Flow<Boolean>

    @Query("SELECT * FROM pending_chat_attachment_deletion ORDER BY id")
    suspend fun pending(): List<PendingChatAttachmentDeletion>

    @Query("""
        SELECT DISTINCT attachmentUriString, attachmentUriStringsJson FROM chat_table
        WHERE attachmentUriString IS NOT NULL OR attachmentUriStringsJson IS NOT NULL
    """)
    suspend fun liveReferences(): List<ChatAttachmentReferences>

    @Query("DELETE FROM pending_chat_attachment_deletion WHERE id = :id")
    suspend fun remove(id: Long)
}
