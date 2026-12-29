package io.github.ninbyo02.lami.db

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.task.TaskProject
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ChatDatabaseLegacyMigrationTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(DATABASE)
    }

    @After fun tearDown() {
        context.deleteDatabase(DATABASE)
    }

    @Test fun `all v16 columns survive migration and reopen with their original values and types`() = runBlocking {
        val before = createLegacy(version = 16, withRows = true)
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
        val before = createLegacy(version = 16, withRows = false)
        withMigratedDatabase { migrated ->
            assertPreserved(before, migrated)
            assertTrue(migrated.chatDao().insertChat(Chat(title = "新規")) > 0)
        }
    }

    @Test fun `alternate v16 keeps history and manifests and adopts attachment cleanup`() = runBlocking {
        val before = createLegacy(version = 16, withRows = true, alternateV16 = true)
        withMigratedDatabase { migrated ->
            assertPreserved(before, migrated)
            val db = migrated.openHelper.writableDatabase
            db.query("SELECT attachmentUriString FROM pending_chat_attachment_deletion").use {
                assertTrue(it.moveToFirst())
                assertEquals("content://fixture/orphan", it.getString(0))
                assertEquals(1, it.count)
            }
            val id = migrated.messageDao().insertMessageAndReturnId(Message(
                chatId = 70, message = "移行後", isSendbyMe = true,
            ))
            assertTrue(id > 210)
            db.execSQL("DELETE FROM user_table WHERE chatId = 70")
            db.query("SELECT messageID FROM chat_table WHERE chatId = 70").use { assertEquals(0, it.count) }
        }
    }

    @Test fun `v17 preserves task rows and message links`() = runBlocking {
        val before = createLegacy(version = 17, withRows = true)
        withMigratedDatabase { migrated ->
            assertPreserved(before, migrated)
            val task = requireNotNull(migrated.taskDao().task("saved-task"))
            assertEquals(70, task.chatId)
            assertEquals(110, task.finalMessageId)
        }
    }

    @Test fun `v18 keeps chats and queued attachments and makes existing tasks unassigned`() = runBlocking {
        val before = createLegacy(version = 18, withRows = true)
        withMigratedDatabase { migrated ->
            assertPreserved(before, migrated)
            val dao = migrated.taskDao()
            val db = migrated.openHelper.writableDatabase
            assertNull(dao.task("saved-task")?.projectId)
            val project = TaskProject(id = "new-project", title = "移行後のプロジェクト")
            dao.insertProject(project)
            db.execSQL("UPDATE agent_task SET projectId = ? WHERE id = 'saved-task'", arrayOf(project.id))
            assertEquals(project.id, dao.task("saved-task")?.projectId)
            db.execSQL("DELETE FROM task_project WHERE id = ?", arrayOf(project.id))
            assertNull(dao.task("saved-task")?.projectId)
            assertPreserved(before, migrated)
        }
    }

    private fun createLegacy(
        version: Int,
        withRows: Boolean,
        alternateV16: Boolean = false,
    ): Map<String, List<List<Any?>>> {
        val schemaVersion = if (alternateV16) 15 else version
        val schemaPath = "io.github.ninbyo02.lami.db.ChatDatabase/$schemaVersion.json"
        val schema = listOf(File("schemas", schemaPath), File("app/schemas", schemaPath)).first { it.isFile }
        val exported = JSONObject(schema.readText()).getJSONObject("database")
        val file = context.getDatabasePath(DATABASE)
        file.parentFile?.mkdirs()
        return SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val entities = exported.getJSONArray("entities").objects()
            for (entity in entities) {
                val table = entity.getString("tableName")
                db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                for (index in entity.optJSONArray("indices")?.objects().orEmpty()) {
                    db.execSQL(index.getString("createSql").replace("\${TABLE_NAME}", table))
                }
                if (withRows && table in setOf("user_table", "chat_table", "pending_chat_attachment_deletion")) {
                    val fields = entity.getJSONArray("fields").objects()
                    seed(db, table, fields, first = true)
                    seed(db, table, fields, first = false)
                }
            }
            for (i in 0 until exported.getJSONArray("setupQueries").length()) {
                db.execSQL(exported.getJSONArray("setupQueries").getString(i))
            }
            if (alternateV16) {
                db.execSQL("ALTER TABLE chat_table ADD COLUMN codexHtmlManifest TEXT")
                db.execSQL("UPDATE room_master_table SET identity_hash = '83446e05f078aebb16f2836cc799178e' WHERE id = 42")
                db.execSQL("UPDATE chat_table SET codexHtmlManifest = '{\"revision\":\"saved\"}' WHERE messageID = 110")
                db.execSQL("""
                    INSERT INTO chat_table(messageID, chatId, message, isSendbyMe, createdAtEpochMs, attachmentUriString)
                    VALUES(210, 99, 'orphan', 1, 1, 'content://fixture/orphan')
                """.trimIndent())
            }
            if (withRows && version >= 17) db.execSQL("""
                INSERT INTO agent_task(id, originKey, planDigest, chatId, title, profileId, policyRevision, planRevision,
                    state, control, version, runVersion, finalMessageId, createdAtEpochMs, updatedAtEpochMs)
                VALUES('saved-task', 'origin', 'plan', 70, '診断', 'local', 1, 1, 'COMPLETED', 'RUN', 2, 1, 110, 5, 6)
            """.trimIndent())
            db.version = version
            val messageColumns = entities.single { it.getString("tableName") == "chat_table" }
                .getJSONArray("fields").objects().map { it.getString("columnName") } +
                listOfNotNull("codexHtmlManifest".takeIf { alternateV16 })
            val queries = buildList {
                add("SELECT * FROM user_table WHERE chatId <= 80 ORDER BY chatId")
                add("SELECT ${messageColumns.joinToString()} FROM chat_table WHERE messageID <= 120 ORDER BY messageID")
                if (!alternateV16) add("SELECT * FROM pending_chat_attachment_deletion ORDER BY id")
                if (version >= 17) {
                    val taskColumns = entities.single { it.getString("tableName") == "agent_task" }
                        .getJSONArray("fields").objects().joinToString { it.getString("columnName") }
                    add("SELECT $taskColumns FROM agent_task ORDER BY id")
                }
            }
            queries.associateWith { sql -> db.rawQuery(sql, null).use { it.values() } }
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
        assertEquals(21, db.version)
        before.forEach { (sql, expected) -> assertEquals(sql, expected, db.query(sql).use { it.values() }) }
        db.query("SELECT name FROM sqlite_master WHERE name IN ('agent_task','task_step','task_attempt','task_approval','task_event')")
            .use { assertEquals(5, it.count) }
    }

    private inline fun withMigratedDatabase(assertions: (ChatDatabase) -> Unit) {
        val database = Room.databaseBuilder(context, ChatDatabase::class.java, DATABASE)
            .addMigrations(MIGRATION_16_17, ChatDatabase.MIGRATION_17_18, ChatDatabase.MIGRATION_18_19,
                ChatDatabase.MIGRATION_19_20, ChatDatabase.MIGRATION_20_21)
            .allowMainThreadQueries().build()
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
        const val DATABASE = "chat-legacy-migration"
    }
}
