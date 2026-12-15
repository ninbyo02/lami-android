package io.github.ninbyo02.lami.db.entity

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.PrimaryKey

data class ChatAttachmentReferences(
    val attachmentUriString: String?,
    val attachmentUriStringsJson: String?,
)

@Entity(tableName = "pending_chat_attachment_deletion")
data class PendingChatAttachmentDeletion(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @Embedded val attachments: ChatAttachmentReferences,
)
