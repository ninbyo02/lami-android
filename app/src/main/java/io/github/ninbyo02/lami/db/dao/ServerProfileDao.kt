package io.github.ninbyo02.lami.db.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Upsert
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.entity.ServerHost
import kotlinx.coroutines.flow.Flow

data class ServerGroup(
    @Embedded val host: ServerHost,
    @Relation(parentColumn = "id", entityColumn = "hostId")
    val connections: List<BaseUrl>,
)

data class ServerConnection(
    @Embedded val endpoint: BaseUrl,
    @Relation(parentColumn = "hostId", entityColumn = "id")
    val host: ServerHost?,
)

@Dao
interface ServerProfileDao {
    @Transaction
    @Query("SELECT * FROM server_host ORDER BY name COLLATE NOCASE, id")
    fun observeGroups(): Flow<List<ServerGroup>>

    @Transaction
    @Query("SELECT * FROM base_url WHERE isActive = 1 LIMIT 1")
    fun observeActive(): Flow<ServerConnection?>

    @Transaction
    @Query("SELECT * FROM base_url WHERE rtrim(url, '/') = rtrim(:url, '/') ORDER BY isActive DESC, id LIMIT 1")
    suspend fun findConnection(url: String): ServerConnection?

    @Query("SELECT * FROM server_host")
    suspend fun hosts(): List<ServerHost>

    @Upsert
    suspend fun saveHost(host: ServerHost)

    @Query("DELETE FROM server_host WHERE id = :hostId")
    suspend fun deleteHost(hostId: String)
}
