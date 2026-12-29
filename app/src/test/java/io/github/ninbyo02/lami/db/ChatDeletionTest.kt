package io.github.ninbyo02.lami.db

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import io.github.ninbyo02.lami.db.dao.ChatUnavailableException
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.db.repository.UserRepository
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ChatDeletionTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun deletingAChatRemovesItsMessagesAndOnlyItsUnsharedManagedAttachments() = runBlocking {
        val single = attachment("first.jpg")
        val nested = attachment("audio-test/録音.wav")
        val shared = attachment("shared image.jpg")
        val external = files.newFile("original.jpg")
        val link = File(files.root, "chat_attachments/link.jpg")
        Files.createSymbolicLink(link.toPath(), external.toPath())
        openInMemory().useDatabase { database ->
            val repository = database.repository()
            val removed = Chat(1, "Delete me")
            val kept = Chat(2, "Keep me")
            repository.newChat(removed)
            repository.newChat(kept)
            repository.insert(
                Message(
                    chatId = removed.chatId, message = "deleted body", isSendbyMe = true,
                    attachmentUriString = single.toURI().toString(),
                    attachmentUriStringsJson = JSONArray(listOf(
                        nested.toURI().toString(), shared.toURI().toString(), external.toURI().toString(),
                        link.toURI().toString(), "content://example.org/photo",
                    )).toString(),
                ),
            )
            repository.insert(
                Message(
                    chatId = kept.chatId, message = "kept body", isSendbyMe = true,
                    attachmentUriString = Uri.fromFile(shared).toString(),
                ),
            )

            repository.deleteChat(removed)
            assertNull(database.chatDao().getChatById(removed.chatId))
            assertEquals(emptyList<Message>(), repository.getMessagesSnapshot(removed.chatId))
            assertEquals(listOf("kept body"), repository.getMessagesSnapshot(kept.chatId).map { it.message })
            assertEquals(1, database.attachmentDeletionDao().pending().size)
            assertTrue(single.isFile)

            val cleanup = ChatAttachmentCleanup(database, files.root)
            assertTrue(cleanup.drainPending())
            assertFalse(single.exists())
            assertFalse(nested.exists())
            assertTrue(shared.isFile)
            assertTrue(external.isFile)
            assertTrue(Files.isSymbolicLink(link.toPath()))
            assertTrue(database.attachmentDeletionDao().pending().isEmpty())

            UserRepository(database).delete(kept)
            assertEquals(emptyList<Message>(), repository.getMessagesSnapshot(kept.chatId))
            assertTrue(cleanup.drainPending())
            assertFalse(shared.exists())
            assertTrue(external.isFile)
        }
    }

    @Test fun aRolledBackDeletionKeepsTheMessagesAndDoesNotQueueTheirFiles() = runBlocking {
        val attachment = attachment("rollback.jpg")
        openInMemory().useDatabase { database ->
            val repository = database.repository()
            val chat = Chat(1, "Retain")
            repository.newChat(chat)
            repository.insert(Message(
                chatId = chat.chatId, message = "original", isSendbyMe = true,
                attachmentUriString = attachment.toURI().toString(),
            ))

            val rolledBack = runCatching {
                database.withTransaction {
                    repository.deleteChat(chat)
                    throw IOException("synthetic rollback")
                }
            }
            assertTrue(rolledBack.exceptionOrNull() is IOException)
            assertEquals(chat, database.chatDao().getChatById(chat.chatId))
            assertEquals(listOf("original"), repository.getMessagesSnapshot(chat.chatId).map { it.message })
            assertTrue(database.attachmentDeletionDao().pending().isEmpty())
            assertTrue(attachment.isFile)
        }
    }

    @Test fun chatUpdatesKeepChildrenAndNewOrphanMessagesAreRejected() = runBlocking {
        openInMemory().useDatabase { database ->
            val repository = database.repository()
            val chat = Chat(1, "Before")
            repository.newChat(chat)
            repository.insert(Message(chatId = chat.chatId, message = "keep me", isSendbyMe = true))
            assertEquals(chat.chatId, repository.newChat(chat.copy(title = "After")))
            assertEquals("After", database.chatDao().getChatById(chat.chatId)?.title)
            assertEquals(listOf("keep me"), repository.getMessagesSnapshot(chat.chatId).map { it.message })
            val orphan = Message(chatId = 99, message = "orphan", isSendbyMe = true)
            val result = runCatching { repository.insert(orphan) }
            assertTrue(result.exceptionOrNull() is ChatUnavailableException)
            // Direct database writes must still be protected by the foreign key.
            val rawWrite = runCatching { database.messageDao().insertMessageRow(orphan) }
            assertTrue(rawWrite.exceptionOrNull() is SQLiteConstraintException)
            assertTrue(repository.getMessagesSnapshot(99).isEmpty())
            assertTrue(database.attachmentDeletionDao().pending().isEmpty())
        }
    }

    @Test fun theCleanupWatcherProcessesCommittedDeletions() = runBlocking {
        val attachment = attachment("watched.jpg")
        openInMemory().useDatabase { database ->
            val repository = database.repository()
            val chat = Chat(1, "Watch")
            repository.newChat(chat)
            repository.insert(Message(
                chatId = chat.chatId, message = "remove", isSendbyMe = true,
                attachmentUriString = attachment.toURI().toString(),
            ))
            val watcher = launch { ChatAttachmentCleanup(database, files.root).watchPending() }
            try {
                repository.deleteChat(chat)
                withTimeout(5_000) { database.attachmentDeletionDao().observePending().first { !it } }
                assertFalse(attachment.exists())
            } finally {
                watcher.cancelAndJoin()
            }
        }
    }

    @Test fun migrationKeepsLiveHistoryAndRetriesOrphanFileDeletionAfterReopen() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val path = File(files.root, "migration.db")
        val shared = attachment("legacy-shared.jpg")
        val orphan = attachment("legacy-orphan.jpg")
        createVersion15(path, shared, orphan)

        openMigrated(context, path).useDatabase { database ->
            val restored = database.messageDao().getMessageById(7)!!
            assertEquals("live history", restored.message)
            assertEquals(17, restored.completionTokens)
            assertEquals(912L, restored.generationDurationNs)
            assertEquals("weather", restored.localWeatherMemory)
            assertNull(database.messageDao().getMessageById(99))
            assertEquals(1, database.attachmentDeletionDao().pending().size)
            val cleanup = ChatAttachmentCleanup(database, files.root) { throw IOException("synthetic failure") }
            assertFalse(cleanup.drainPending())
            assertTrue(orphan.isFile)
            assertEquals(1, database.attachmentDeletionDao().pending().size)
        }

        openMigrated(context, path).useDatabase { database ->
            val id = database.messageDao().insertMessageAndReturnId(Message(chatId = 1, message = "next", isSendbyMe = true))
            assertTrue(id > 99)
            assertTrue(ChatAttachmentCleanup(database, files.root).drainPending())
            assertFalse(orphan.exists())
            assertTrue(shared.isFile)
            assertTrue(database.attachmentDeletionDao().pending().isEmpty())
        }
    }

    private fun createVersion15(path: File, shared: File, orphan: File) {
        val schema = JSONObject(File("schemas/io.github.ninbyo02.lami.db.ChatDatabase/15.json").readText())
            .getJSONObject("database").getJSONArray("entities")
        SQLiteDatabase.openOrCreateDatabase(path, null).use { database ->
            for (index in 0 until schema.length()) {
                val table = schema.getJSONObject(index)
                database.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", table.getString("tableName")))
            }
            database.execSQL("INSERT INTO user_table(chatId, title, titleSource) VALUES(1, 'legacy chat', 'MANUAL')")
            database.execSQL(
                """
                INSERT INTO chat_table(messageID, chatId, message, isSendbyMe, createdAtEpochMs,
                    attachmentUriString, completionTokens, generationDurationNs, localWeatherMemory)
                VALUES(7, 1, 'live history', 1, 123, ?, 17, 912, 'weather')
                """.trimIndent(),
                arrayOf(shared.toURI().toString()),
            )
            database.execSQL(
                """
                INSERT INTO chat_table(messageID, chatId, message, isSendbyMe, createdAtEpochMs, attachmentUriStringsJson)
                VALUES(99, 2, 'old orphan', 1, 124, ?)
                """.trimIndent(),
                arrayOf(JSONArray(listOf(orphan.toURI().toString(), shared.toURI().toString())).toString()),
            )
            database.version = 15
        }
    }

    private fun attachment(path: String) = File(files.root, "chat_attachments/$path").apply {
        parentFile!!.mkdirs()
        writeText("synthetic attachment")
    }

    private fun openMigrated(context: Context, path: File) =
        Room.databaseBuilder(context, ChatDatabase::class.java, path.absolutePath)
            .addMigrations(
                ChatDatabase.MIGRATION_15_16, MIGRATION_16_17, ChatDatabase.MIGRATION_17_18, ChatDatabase.MIGRATION_18_19,
                ChatDatabase.MIGRATION_19_20,
                ChatDatabase.MIGRATION_20_21,
            ).build()

    private fun openInMemory() =
        Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ChatDatabase::class.java).build()

    private inline fun <T> ChatDatabase.useDatabase(block: (ChatDatabase) -> T): T = try {
        block(this)
    } finally {
        close()
    }

    private fun ChatDatabase.repository() = ChatRepository(messageDao(), chatDao())
}
