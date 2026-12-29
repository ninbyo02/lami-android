package io.github.ninbyo02.lami.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.ninbyo02.lami.db.dao.ChatAttachmentDeletionDao
import io.github.ninbyo02.lami.db.dao.ChatDao
import io.github.ninbyo02.lami.db.dao.CodexConversationDao
import io.github.ninbyo02.lami.db.dao.MessageDao
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.CodexConversationRecord
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.PendingChatAttachmentDeletion
import io.github.ninbyo02.lami.db.entity.TitleSource
import io.github.ninbyo02.lami.task.AgentTask
import io.github.ninbyo02.lami.task.TaskApproval
import io.github.ninbyo02.lami.task.TaskAttempt
import io.github.ninbyo02.lami.task.TaskDao
import io.github.ninbyo02.lami.task.TaskEvent
import io.github.ninbyo02.lami.task.TaskProject
import io.github.ninbyo02.lami.task.TaskStep
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

@Database(
    entities = [
        Chat::class,
        CodexConversationRecord::class,
        Message::class,
        PendingChatAttachmentDeletion::class,
        TaskProject::class,
        AgentTask::class,
        TaskStep::class,
        TaskAttempt::class,
        TaskApproval::class,
        TaskEvent::class,
    ],
    version = 21,
    exportSchema = true,
)
abstract class ChatDatabase : RoomDatabase() {
    abstract fun messageDao(): MessageDao
    abstract fun chatDao(): ChatDao
    abstract fun codexConversationDao(): CodexConversationDao
    abstract fun attachmentDeletionDao(): ChatAttachmentDeletionDao
    abstract fun taskDao(): TaskDao

    // Repositories sharing this database must agree about which chats are in use.
    internal val displayedChats = DisplayedChatRegistry()

    companion object {
        @Volatile
        private var INSTANCE: ChatDatabase? = null
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE user_table ADD COLUMN titleSource TEXT NOT NULL DEFAULT '${TitleSource.MANUAL}'"
                )
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE chat_table ADD COLUMN attachmentUriString TEXT"
                )
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE chat_table ADD COLUMN attachmentUriStringsJson TEXT"
                )
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 既存行の backfill は行わず、追加列は NULL のまま残す。
                // そのため統計値は v5 移行後に新規保存されたメッセージのみ保持される。
                db.execSQL("ALTER TABLE chat_table ADD COLUMN completionTokens INTEGER")
                db.execSQL("ALTER TABLE chat_table ADD COLUMN generationTimeMs INTEGER")
                db.execSQL("ALTER TABLE chat_table ADD COLUMN evalDurationNs INTEGER")
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_table ADD COLUMN modelName TEXT")
                db.execSQL("ALTER TABLE chat_table ADD COLUMN inputTokens INTEGER")
                db.execSQL("ALTER TABLE chat_table ADD COLUMN totalTokens INTEGER")
                db.execSQL("ALTER TABLE chat_table ADD COLUMN tokensPerSecond REAL")
                db.execSQL("ALTER TABLE chat_table ADD COLUMN inferenceTimeSec REAL")
            }
        }

        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_table ADD COLUMN finishReason TEXT")
                db.execSQL("ALTER TABLE chat_table ADD COLUMN imageInputCount INTEGER")
            }
        }

        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_table ADD COLUMN timeToFirstTokenMs INTEGER")
            }
        }

        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_table ADD COLUMN loadDurationNs INTEGER")
                db.execSQL("ALTER TABLE chat_table ADD COLUMN promptEvalDurationNs INTEGER")
            }
        }

        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_table ADD COLUMN generationDurationNs INTEGER")
            }
        }

        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_table ADD COLUMN localSourceSummary TEXT")
            }
        }

        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_table ADD COLUMN charsPerSecond REAL")
                db.execSQL("ALTER TABLE chat_table ADD COLUMN tokenCountMode TEXT")
                db.execSQL("ALTER TABLE chat_table ADD COLUMN inferenceNotes TEXT")
                db.execSQL("ALTER TABLE chat_table ADD COLUMN decodeDurationMs INTEGER")
                db.execSQL("ALTER TABLE chat_table ADD COLUMN totalDurationMs INTEGER")
            }
        }

        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 既存履歴は正確な作成時刻を持たないため 0 のままにし、UI側で非表示にする。
                db.execSQL("ALTER TABLE chat_table ADD COLUMN createdAtEpochMs INTEGER NOT NULL DEFAULT 0")
            }
        }

        internal val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE chat_table ADD COLUMN status TEXT NOT NULL DEFAULT 'COMPLETED'"
                )
                db.execSQL("ALTER TABLE chat_table ADD COLUMN errorCode TEXT")
                db.execSQL(
                    "ALTER TABLE chat_table ADD COLUMN updatedAtEpochMs INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "UPDATE chat_table SET updatedAtEpochMs = createdAtEpochMs"
                )
            }
        }

        internal val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_table ADD COLUMN localWeatherMemory TEXT")
            }
        }

        internal val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) = migrateAttachmentCleanup(db, preserveCodexManifest = false)
        }

        internal val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val hasDeletionQueue = db.query(
                    "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'pending_chat_attachment_deletion'"
                ).use { it.moveToFirst() }
                val hasCodexManifest = hasColumn(db, "chat_table", "codexHtmlManifest")
                // Local v16/v17 builds added response metadata before the task tables
                // and attachment cleanup were integrated. Preserve both layouts.
                if (!hasDeletionQueue) {
                    migrateAttachmentCleanup(
                        db,
                        preserveCodexManifest = hasCodexManifest,
                        preserveOriginalResponse = hasColumn(db, "chat_table", "originalResponse"),
                    )
                }
                // This migration uses IF NOT EXISTS, so it also repairs local v17
                // databases that reached this version without the task tables.
                MIGRATION_16_17.migrate(db)
                if (!hasCodexManifest) db.execSQL("ALTER TABLE chat_table ADD COLUMN codexHtmlManifest TEXT")
            }
        }

        private fun hasColumn(db: SupportSQLiteDatabase, table: String, column: String): Boolean =
            db.query("PRAGMA table_info($table)").use { columns ->
                val name = columns.getColumnIndexOrThrow("name")
                generateSequence { if (columns.moveToNext()) columns.getString(name) else null }
                    .any { it == column }
            }

        private fun migrateAttachmentCleanup(
            db: SupportSQLiteDatabase,
            preserveCodexManifest: Boolean,
            preserveOriginalResponse: Boolean = false,
        ) {
            val preservedColumns = buildList {
                if (preserveCodexManifest) add("codexHtmlManifest")
                if (preserveOriginalResponse) add("originalResponse")
            }
            val optionalColumnDefinitions = preservedColumns.joinToString(separator = "") { " $it TEXT," }
            val optionalColumnNames = preservedColumns.joinToString(separator = "") { ", $it" }
            db.execSQL("""
                CREATE TABLE pending_chat_attachment_deletion (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    attachmentUriString TEXT,
                    attachmentUriStringsJson TEXT
                )
            """.trimIndent())
            db.execSQL("""
                INSERT INTO pending_chat_attachment_deletion (attachmentUriString, attachmentUriStringsJson)
                SELECT attachmentUriString, attachmentUriStringsJson FROM chat_table
                WHERE chatId NOT IN (SELECT chatId FROM user_table)
                  AND (attachmentUriString IS NOT NULL OR attachmentUriStringsJson IS NOT NULL)
            """.trimIndent())
            db.execSQL("""
                CREATE TABLE chat_table_v16 (
                    messageID INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    chatId INTEGER NOT NULL,
                    message TEXT NOT NULL,
                    isSendbyMe INTEGER NOT NULL,
                    attachmentUriString TEXT,
                    attachmentUriStringsJson TEXT,
                    completionTokens INTEGER,
                    generationTimeMs INTEGER,
                    generationDurationNs INTEGER,
                    evalDurationNs INTEGER,
                    loadDurationNs INTEGER,
                    promptEvalDurationNs INTEGER,
                    modelName TEXT,
                    inputTokens INTEGER,
                    totalTokens INTEGER,
                    tokensPerSecond REAL,
                    charsPerSecond REAL,
                    tokenCountMode TEXT,
                    inferenceNotes TEXT,
                    inferenceTimeSec REAL,
                    decodeDurationMs INTEGER,
                    totalDurationMs INTEGER,
                    finishReason TEXT,
                    localSourceSummary TEXT,
                    timeToFirstTokenMs INTEGER,
                    imageInputCount INTEGER,
                    createdAtEpochMs INTEGER NOT NULL,
                    status TEXT NOT NULL DEFAULT 'COMPLETED',
                    errorCode TEXT,
                    updatedAtEpochMs INTEGER NOT NULL DEFAULT 0,
                    localWeatherMemory TEXT,$optionalColumnDefinitions
                    FOREIGN KEY(chatId) REFERENCES user_table(chatId) ON DELETE CASCADE
                )
            """.trimIndent())
            // Earlier upgrades added columns in a different order from a fresh database.
            val columns = """
                messageID, chatId, message, isSendbyMe, attachmentUriString, attachmentUriStringsJson,
                completionTokens, generationTimeMs, generationDurationNs, evalDurationNs, loadDurationNs,
                promptEvalDurationNs, modelName, inputTokens, totalTokens, tokensPerSecond, charsPerSecond,
                tokenCountMode, inferenceNotes, inferenceTimeSec, decodeDurationMs, totalDurationMs,
                finishReason, localSourceSummary, timeToFirstTokenMs, imageInputCount, createdAtEpochMs,
                status, errorCode, updatedAtEpochMs, localWeatherMemory$optionalColumnNames
            """.trimIndent()
            db.execSQL("""
                INSERT INTO chat_table_v16 ($columns)
                SELECT $columns FROM chat_table WHERE chatId IN (SELECT chatId FROM user_table)
            """.trimIndent())
            db.execSQL("""
                INSERT INTO sqlite_sequence(name, seq)
                SELECT 'chat_table_v16', 0
                WHERE NOT EXISTS (SELECT 1 FROM sqlite_sequence WHERE name = 'chat_table_v16')
            """.trimIndent())
            db.execSQL("""
                UPDATE sqlite_sequence
                SET seq = MAX(seq, COALESCE((SELECT seq FROM sqlite_sequence WHERE name = 'chat_table'), 0))
                WHERE name = 'chat_table_v16'
            """.trimIndent())
            db.execSQL("DROP TABLE chat_table")
            db.execSQL("ALTER TABLE chat_table_v16 RENAME TO chat_table")
            db.execSQL("CREATE INDEX index_chat_table_chatId ON chat_table (chatId)")
        }

        internal val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) = ensureTaskProjects(db)
        }

        internal val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // The installed v19 schema contains projects. An integration v19
                // schema added originalResponse instead. Keep both sets of data.
                ensureTaskProjects(db)
                if (!hasColumn(db, "chat_table", "originalResponse")) {
                    db.execSQL("ALTER TABLE chat_table ADD COLUMN originalResponse TEXT")
                }
            }
        }

        internal val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE codex_conversation (
                        chatId INTEGER NOT NULL PRIMARY KEY,
                        token TEXT NOT NULL,
                        hasLegacyId INTEGER NOT NULL,
                        FOREIGN KEY(chatId) REFERENCES user_table(chatId) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.compileStatement("INSERT INTO codex_conversation VALUES (?, ?, 1)").use { insert ->
                    db.query("SELECT chatId FROM user_table").use { chats ->
                        while (chats.moveToNext()) {
                            insert.bindLong(1, chats.getLong(0))
                            insert.bindString(2, UUID.randomUUID().toString())
                            insert.executeInsert()
                        }
                    }
                }
            }
        }

        private fun ensureTaskProjects(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS task_project (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL)")
            if (!hasColumn(db, "agent_task", "projectId")) {
                db.execSQL("ALTER TABLE agent_task ADD COLUMN projectId TEXT REFERENCES task_project(id) ON DELETE SET NULL")
            }
            db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_task_projectId ON agent_task (projectId)")
        }

        fun getDatabase(context: Context): ChatDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE?.let { return@synchronized it }
                val appContext = context.applicationContext
                val db = Room.databaseBuilder(
                    appContext,
                    ChatDatabase::class.java,
                    "chat-database"
                )
                    .addMigrations(
                        MIGRATION_1_2,
                        MIGRATION_2_3,
                        MIGRATION_3_4,
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8,
                        MIGRATION_8_9,
                        MIGRATION_9_10,
                        MIGRATION_10_11,
                        MIGRATION_11_12,
                        MIGRATION_12_13,
                        MIGRATION_13_14,
                        MIGRATION_14_15,
                        MIGRATION_15_16,
                        MIGRATION_16_17,
                        MIGRATION_17_18,
                        MIGRATION_18_19,
                        MIGRATION_19_20,
                        MIGRATION_20_21,
                    )
                    .build()
                INSTANCE = db
                cleanupScope.launch {
                    ChatAttachmentCleanup(db, appContext.filesDir).watchPending()
                }
                db
            }
        }
    }
}

internal class DisplayedChatRegistry {
    val mutex = Mutex()
    val owners = mutableMapOf<Any, Int>()
}
