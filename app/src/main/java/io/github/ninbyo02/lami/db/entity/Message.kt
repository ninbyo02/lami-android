package io.github.ninbyo02.lami.db.entity

import androidx.room.Entity
import androidx.room.ColumnInfo
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "chat_table",
    foreignKeys = [ForeignKey(
        entity = Chat::class,
        parentColumns = ["chatId"],
        childColumns = ["chatId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("chatId")],
)
data class Message(
    @PrimaryKey(autoGenerate = true) val messageID: Int = 0,
    val chatId: Int,
    val message: String,
    val isSendbyMe: Boolean,
    val attachmentUriString: String? = null,
    val attachmentUriStringsJson: String? = null,
    val completionTokens: Int? = null,
    val generationTimeMs: Long? = null,
    val generationDurationNs: Long? = null,
    val evalDurationNs: Long? = null,
    val loadDurationNs: Long? = null,
    val promptEvalDurationNs: Long? = null,
    val modelName: String? = null,
    val inputTokens: Int? = null,
    val totalTokens: Int? = null,
    val tokensPerSecond: Double? = null,
    val charsPerSecond: Double? = null,
    val tokenCountMode: String? = null,
    val inferenceNotes: String? = null,
    val inferenceTimeSec: Double? = null,
    val decodeDurationMs: Long? = null,
    val totalDurationMs: Long? = null,
    val finishReason: String? = null,
    val localSourceSummary: String? = null,
    val timeToFirstTokenMs: Long? = null,
    val imageInputCount: Int? = null,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "'COMPLETED'")
    val status: String = MessageStatus.COMPLETED,
    val errorCode: String? = null,
    @ColumnInfo(defaultValue = "0")
    val updatedAtEpochMs: Long = createdAtEpochMs,
    val localWeatherMemory: String? = null,
    val codexHtmlManifest: String? = null,
    val originalResponse: String? = null,
)

internal const val CALENDAR_HISTORY_SOURCE_PREFIX = "lami_calendar_history_v1:"

internal fun Message.isCalendarReadHistory(): Boolean =
    !isSendbyMe && localSourceSummary?.startsWith(CALENDAR_HISTORY_SOURCE_PREFIX) == true

internal const val INTENT_MEMORY_HISTORY_SOURCE = "lami_intent_memory_review_v1"
internal fun Message.isIntentMemoryReviewHistory(): Boolean = localSourceSummary == INTENT_MEMORY_HISTORY_SOURCE
