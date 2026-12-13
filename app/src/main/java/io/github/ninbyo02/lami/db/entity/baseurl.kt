package io.github.ninbyo02.lami.db.entity

import androidx.room.Entity
import androidx.room.ColumnInfo
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "base_url",
    foreignKeys = [ForeignKey(
        entity = ServerHost::class,
        parentColumns = ["id"],
        childColumns = ["hostId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("hostId")],
)
data class BaseUrl(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val url: String,
    val isActive: Boolean = false,
    val hostId: String? = null,
    val provider: String? = null,
    val label: String? = null,
    val apiKey: String? = null,
    val unloadMode: String? = null,
    @ColumnInfo(defaultValue = "0") val exactApiPath: Boolean = false,
)
