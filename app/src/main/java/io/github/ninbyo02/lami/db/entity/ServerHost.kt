package io.github.ninbyo02.lami.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "server_host")
data class ServerHost(
    @PrimaryKey val id: String,
    val name: String,
    val address: String,
    val unloadMode: String,
    val codexUrl: String = "",
    val codexKey: String = "",
)
