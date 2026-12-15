package io.github.ninbyo02.lami.db

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ChatDatabaseMigration16To17Test {
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(DATABASE)
    }

    @After fun tearDown() {
        context.deleteDatabase(DATABASE)
    }

    @Test fun `all v16 columns survive migration and reopen with their original values and types`() = runBlocking {
        val before = createV16(withRows = true)
        withMigratedDatabase { migrated ->
            assertPreserved(before, migrated)
            val chatId = migrated.chatDao().insertChat(Chat(title = "移行後の会話"))
            val messageId = migrated.messageDao().insertMessageAndReturnId(Message(
                chatId = chatId.toInt(), message = "移行後のメッセージ", isSendbyMe = true,
            ))
            assertTrue(chatId > 80)
            assertTrue(messageId > 120)
        }
        withMigratedDatabase { reopened -> assertPreserved(before, reopened) }
    }

    @Test fun `empty v16 database upgrades and remains writable`() = runBlocking {
        val before = createV16(withRows = false)
        withMigratedDatabase { migrated ->
            assertPreserved(before, migrated)
            assertTrue(migrated.chatDao().insertChat(Chat(title = "新規")) > 0)
        }
    }

    private fun createV16(withRows: Boolean): Map<String, List<List<Any?>>> {
        val schemaPath = "io.github.ninbyo02.lami.db.ChatDatabase/16.json"
        val schema = listOf(File("schemas", schemaPath), File("app/schemas", schemaPath)).first { it.isFile }
        val exported = JSONObject(schema.readText()).getJSONObject("database")
        val file = context.getDatabasePath(DATABASE)
        file.parentFile?.mkdirs()
        return SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            for (entity in exported.getJSONArray("entities").objects()) {
                val table = entity.getString("tableName")
                db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                for (index in entity.optJSONArray("indices")?.objects().orEmpty()) {
                    db.execSQL(index.getString("createSql").replace("\${TABLE_NAME}", table))
                }
                if (withRows) {
                    val fields = entity.getJSONArray("fields").objects()
                    seed(db, table, fields, first = true)
                    seed(db, table, fields, first = false)
                }
            }
            for (i in 0 until exported.getJSONArray("setupQueries").length()) {
                db.execSQL(exported.getJSONArray("setupQueries").getString(i))
            }
            db.version = 16
            originalQueries.associateWith { sql -> db.rawQuery(sql, null).use { it.values() } }
        }
    }

    private fun seed(db: SQLiteDatabase, table: String, fields: List<JSONObject>, first: Boolean) {
        val columns = fields.map { it.getString("columnName") }
        val values: List<Any?> = fields.mapIndexed { index, field ->
            val column = columns[index]
            when {
                column == "chatId" -> if (first) 70L else 80L
                column == "messageID" -> if (first) 110L else 120L
                column == "id" -> if (first) 130L else 140L
                column == "isSendbyMe" -> if (first) 0L else 1L
                column == "status" -> if (first) MessageStatus.GENERATING else MessageStatus.COMPLETED
                column == "titleSource" -> if (first) "MANUAL" else "AUTO"
                column == "message" -> if (first) "履歴 🐈\n```kotlin\nprintln(42)\n```\n".repeat(3500) else ""
                !first && !field.optBoolean("notNull", false) && index % 2 == 0 -> null
                column == "attachmentUriStringsJson" -> """["content://fixture/一","content://fixture/二"]"""
                column == "localWeatherMemory" -> """{"地点":"東京","予報":"晴れ"}"""
                column.endsWith("Ms") || column.endsWith("Ns") -> 9_000_000_000L + index
                field.getString("affinity") == "INTEGER" -> 42L + index
                field.getString("affinity") == "REAL" -> index + 0.125
                else -> "値:$column 🍵"
            }
        }
        val placeholders = columns.joinToString { "?" }
        db.execSQL("INSERT INTO $table (${columns.joinToString()}) VALUES ($placeholders)", values.toTypedArray())
    }

    private fun assertPreserved(before: Map<String, List<List<Any?>>>, database: ChatDatabase) {
        val db = database.openHelper.writableDatabase
        assertEquals(17, db.version)
        before.forEach { (sql, expected) -> assertEquals(sql, expected, db.query(sql).use { it.values() }) }
        db.query("SELECT name FROM sqlite_master WHERE name IN ('agent_task','task_step','task_attempt','task_approval','task_event')")
            .use { assertEquals(5, it.count) }
    }

    private inline fun withMigratedDatabase(assertions: (ChatDatabase) -> Unit) {
        val database = Room.databaseBuilder(context, ChatDatabase::class.java, DATABASE)
            .addMigrations(MIGRATION_16_17).allowMainThreadQueries().build()
        try {
            assertions(database)
        } finally {
            database.close()
        }
    }

    private fun Cursor.values(): List<List<Any?>> = buildList {
        while (moveToNext()) {
            add(List(columnCount) { index ->
                when (getType(index)) {
                    Cursor.FIELD_TYPE_INTEGER -> getLong(index)
                    Cursor.FIELD_TYPE_FLOAT -> getDouble(index)
                    Cursor.FIELD_TYPE_STRING -> getString(index).toByteArray(Charsets.UTF_8).toList()
                    Cursor.FIELD_TYPE_NULL -> null
                    else -> getBlob(index).toList()
                }
            })
        }
    }

    private fun JSONArray.objects() = List(length()) { getJSONObject(it) }

    private companion object {
        const val DATABASE = "chat-migration-16-17"
        val originalQueries = listOf(
            "SELECT * FROM user_table WHERE chatId <= 80 ORDER BY chatId",
            "SELECT * FROM chat_table WHERE messageID <= 120 ORDER BY messageID",
            "SELECT * FROM pending_chat_attachment_deletion ORDER BY id",
            """
            SELECT name, sql FROM sqlite_master
            WHERE name IN ('user_table', 'chat_table', 'pending_chat_attachment_deletion')
            ORDER BY name
            """.trimIndent(),
        )
    }
}
