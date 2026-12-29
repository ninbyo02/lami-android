package io.github.ninbyo02.lami.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey

@Entity(
    tableName = "codex_conversation",
    foreignKeys = [
        ForeignKey(
            entity = Chat::class,
            parentColumns = ["chatId"],
            childColumns = ["chatId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class CodexConversationRecord(
    @PrimaryKey val chatId: Int,
    val token: String,
    val hasLegacyId: Boolean,
)
