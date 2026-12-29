package io.github.ninbyo02.lami.db

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.provider.Settings
import androidx.room.Room
import io.github.ninbyo02.lami.codex.CodexConversation
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import java.io.File
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class ChatDatabaseMigrationTo20Test {
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(DATABASE)
    }

    @After fun tearDown() {
        context.deleteDatabase(DATABASE)
    }

    @Test fun `installed v19 database preserves chat history and project tasks`() = runBlocking {
        val before = createLegacyDatabase(19)
        withMigratedDatabase { migrated ->
            assertPreserved(before, migrated)
            assertEquals("project", migrated.taskDao().task("task")?.projectId)
            assertNull(migrated.messageDao().getMessageById(70)?.originalResponse)
            assertEquals(7L, migrated.chatDao().insertChat(Chat(chatId = 7, title = "Renamed")))
            val message = requireNotNull(migrated.messageDao().getMessageById(70))
            assertEquals("Saved response", message.message)
            migrated.messageDao().updateMessage(message.copy(originalResponse = "Original response"))
            val newId = migrated.messageDao().insertMessageAndReturnId(
                Message(chatId = 7, message = "After migration", isSendbyMe = true),
            )
            assertTrue(newId > 70)
        }
        withMigratedDatabase { reopened ->
            assertEquals("Original response", reopened.messageDao().getMessageById(70)?.originalResponse)
            assertEquals("project", reopened.taskDao().task("task")?.projectId)
        }
    }

    @Test fun `alternate v19 with original response preserves tasks and gains projects`() = runBlocking {
        val before = createLegacyDatabase(19, responseLayout = true)
        withMigratedDatabase { migrated ->
            assertPreserved(before, migrated)
            assertEquals("Original response", migrated.messageDao().getMessageById(70)?.originalResponse)
            assertNull(migrated.taskDao().task("task")?.projectId)
        }
    }

    @Test fun `local v17 database preserves original response and HTML manifest`() = runBlocking {
        val before = createLegacyDatabase(17)
        withMigratedDatabase { migrated ->
            assertPreserved(before, migrated)
            assertEquals("Original response", migrated.messageDao().getMessageById(70)?.originalResponse)
            assertEquals("Saved manifest", migrated.messageDao().getMessageById(70)?.codexHtmlManifest)
            assertTrue(migrated.taskDao().steps("task").isEmpty())
        }
    }

    @Test fun `local v16 database preserves HTML manifest`() = runBlocking {
        val before = createLegacyDatabase(16)
        withMigratedDatabase { migrated -> assertPreserved(before, migrated) }
    }

    @Test fun `v18 database preserves existing task records`() = runBlocking {
        val before = createLegacyDatabase(18)
        withMigratedDatabase { migrated -> assertPreserved(before, migrated) }
    }

    @Test fun `v20 chat gets a persistent opaque identity and only legacy chats have a compatibility key`() = runBlocking {
        val before = createLegacyDatabase(20)
        val androidId = "a1b2c3d4e5f60718"
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, androidId)
        val savedIdentity = withMigratedDatabase { migrated ->
            assertPreserved(before, migrated)
            val identities = migrated.codexConversationDao()
            val old = requireNotNull(identities.getOrCreate(7))
            assertTrue(old.hasLegacyId)
            assertEquals(old.token, UUID.fromString(old.token).toString())
            val legacy = CodexConversation.from(old, context)
            assertFalse(legacy.id.contains(androidId))
            assertEquals("646e5b73484cf846d7ccd100ea39b5de89fde0f39984fe9b373435f072245884", legacy.legacyChatKey)
            val newChatId = migrated.chatDao().insertChat(Chat(title = "New chat")).toInt()
            val first = async { identities.getOrCreate(newChatId) }
            val second = async { identities.getOrCreate(newChatId) }
            val fresh = requireNotNull(first.await())
            assertEquals(fresh, second.await())
            assertFalse(fresh.hasLegacyId)
            assertNotEquals(old.token, fresh.token)
            assertNull(CodexConversation.from(fresh, context).legacyChatKey)
            old
        }
        withMigratedDatabase { reopened ->
            val identities = reopened.codexConversationDao()
            assertEquals(savedIdentity, identities.getOrCreate(7))
            reopened.chatDao().deleteChat(requireNotNull(reopened.chatDao().getChatById(7)))
            assertNull(identities.getOrCreate(7))
        }
    }

    private fun createLegacyDatabase(
        version: Int,
        responseLayout: Boolean = false,
    ): Map<String, List<List<String?>>> {
        // The local v16/v17 builds predated the attachment cleanup and task tables.
        // Reconstruct their layouts without overwriting the historical published schemas.
        val schemaVersion = when {
            version <= 17 -> 15
            responseLayout -> 18
            else -> version
        }
        val schemaPath = "io.github.ninbyo02.lami.db.ChatDatabase/$schemaVersion.json"
        val schema = listOf(File("schemas", schemaPath), File("app/schemas", schemaPath)).first { it.isFile }
        val exported = JSONObject(schema.readText()).getJSONObject("database")
        val entities = exported.getJSONArray("entities")
        val database = context.getDatabasePath(DATABASE)
        database.parentFile?.mkdirs()
        return SQLiteDatabase.openOrCreateDatabase(database, null).use { db ->
            val tableNames = (0 until entities.length()).map { index ->
                val entity = entities.getJSONObject(index)
                val table = entity.getString("tableName")
                db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                entity.optJSONArray("indices")?.let { indices ->
                    for (i in 0 until indices.length()) {
                        db.execSQL(indices.getJSONObject(i).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                }
                table
            }
            exported.getJSONArray("setupQueries").let { queries ->
                for (i in 0 until queries.length()) db.execSQL(queries.getString(i))
            }
            if (version <= 17) {
                db.execSQL("ALTER TABLE chat_table ADD COLUMN codexHtmlManifest TEXT")
                val identityHash = if (version == 16) "83446e05f078aebb16f2836cc799178e" else "29be9c8630b832ffaea98fae669161ee"
                db.execSQL("UPDATE room_master_table SET identity_hash = ? WHERE id = 42", arrayOf(identityHash))
            }
            if (version == 17 || responseLayout) {
                db.execSQL("ALTER TABLE chat_table ADD COLUMN originalResponse TEXT")
            }
            db.execSQL("INSERT INTO user_table(chatId, title, titleSource) VALUES(7, 'Saved chat', 'MANUAL')")
            db.execSQL("""
                INSERT INTO chat_table(messageID, chatId, message, isSendbyMe, createdAtEpochMs, codexHtmlManifest)
                VALUES(70, 7, 'Saved response', 0, 123, 'Saved manifest')
            """.trimIndent())
            if (version == 17 || responseLayout) {
                db.execSQL("UPDATE chat_table SET originalResponse = 'Original response' WHERE messageID = 70")
            }
            if ("agent_task" in tableNames) seedTask(db, "task_project" in tableNames)
            if ("pending_chat_attachment_deletion" in tableNames) {
                db.execSQL("INSERT INTO pending_chat_attachment_deletion(id, attachmentUriString) VALUES(1, 'content://fixture/old')")
            }
            db.version = version
            tableNames.associate { table ->
                val columns = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                    buildList { while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name"))) }
                }
                val sql = "SELECT ${columns.joinToString()} FROM $table ORDER BY ${columns.first()}"
                sql to db.rawQuery(sql, null).use { it.rows() }
            }
        }
    }

    private fun seedTask(db: SQLiteDatabase, hasProjects: Boolean) {
        db.execSQL("""
            INSERT INTO agent_task(id, originKey, planDigest, chatId, title, profileId, policyRevision,
                planRevision, state, control, version, runVersion, finalMessageId, createdAtEpochMs, updatedAtEpochMs)
            VALUES('task', 'origin', 'plan', 7, 'Saved task', 'local', 1, 1, 'COMPLETED', 'RUN', 2, 1, 70, 5, 6)
        """.trimIndent())
        if (hasProjects) {
            db.execSQL("INSERT INTO task_project(id, title) VALUES('project', 'Saved project')")
            db.execSQL("UPDATE agent_task SET projectId = 'project' WHERE id = 'task'")
        }
        db.execSQL("""
            INSERT INTO task_step(id, taskId, ordinal, capabilityId, providerId, providerRevision, principalRef,
                targetRevision, destinationLabel, inputSchemaVersion, inputJson, reviewText, effect, requiresApproval,
                timeoutMs, operationKey, subjectHash, state, fence, retryable)
            VALUES('step', 'task', 0, 'read', 'local', '1', 'user', '1', 'calendar', 1, '{}', 'Review',
                'READ_ONLY', 0, 1000, 'operation', 'subject', 'SUCCEEDED', 1, 0)
        """.trimIndent())
        db.execSQL("""
            INSERT INTO task_attempt(id, stepId, fence, ownerSession, operationKey, state, startedAtEpochMs)
            VALUES('attempt', 'step', 1, 'session', 'operation', 'SUCCEEDED', 5)
        """.trimIndent())
        db.execSQL("""
            INSERT INTO task_approval(id, stepId, subjectHash, planRevision, processSession, reviewText, state,
                requestedAtEpochMs, expiresAtEpochMs, expiresAtElapsedMs)
            VALUES('approval', 'step', 'subject', 1, 'session', 'Review', 'CONSUMED', 1, 5, 5)
        """.trimIndent())
        db.execSQL("""
            INSERT INTO task_event(id, taskId, sequence, kind, summary, occurredAtEpochMs, taskVersionAfter)
            VALUES('event', 'task', 1, 'completed', 'Saved event', 6, 2)
        """.trimIndent())
    }

    private fun assertPreserved(before: Map<String, List<List<String?>>>, migrated: ChatDatabase) {
        val db = migrated.openHelper.writableDatabase
        assertEquals(21, db.version)
        before.forEach { (sql, expected) -> assertEquals(sql, expected, db.query(sql).use { it.rows() }) }
        db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
    }

    private inline fun <T> withMigratedDatabase(assertions: (ChatDatabase) -> T): T {
        val database = Room.databaseBuilder(context, ChatDatabase::class.java, DATABASE)
            .addMigrations(
                MIGRATION_16_17,
                ChatDatabase.MIGRATION_17_18,
                ChatDatabase.MIGRATION_18_19,
                ChatDatabase.MIGRATION_19_20,
                ChatDatabase.MIGRATION_20_21,
            )
            .allowMainThreadQueries()
            .build()
        try {
            return assertions(database)
        } finally {
            database.close()
        }
    }

    private fun Cursor.rows(): List<List<String?>> = buildList {
        while (moveToNext()) add(List(columnCount) { index -> getString(index) })
    }

    private companion object {
        const val DATABASE = "chat-migration-to-20"
    }
}
