package io.github.ninbyo02.lami.db.repository

import android.database.sqlite.SQLiteException
import androidx.room.Room
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.TitleSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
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
class ChatRepositoryTitleTransactionTest {
    private lateinit var database: ChatDatabase
    private lateinit var repository: ChatRepository

    @Volatile
    private var onQuery: (String) -> Unit = {}

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ChatDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback({ sql, _ -> onQuery(sql) }, Executor { it.run() })
            .build()
        repository = ChatRepository(database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `title write failure rolls back both rows of a completed turn and allows retry`() = runTest {
        val chatId = newPlaceholder()
        val image = "file:///attachments/prompt.jpg"
        failTitleUpdates()
        val failed = runCatching { repository.insertCompletedTurn(chatId, "最初の質問", "回答", image) }
        assertTrue(failed.exceptionOrNull() is SQLiteException)
        assertTrue(repository.getMessagesSnapshot(chatId).isEmpty())
        assertPlaceholder(chatId)

        allowTitleUpdates()
        val replyId = repository.insertCompletedTurn(chatId, "最初の質問", "回答", image)
        val (prompt, reply) = repository.getMessagesSnapshot(chatId).also { assertEquals(2, it.size) }
        assertEquals(image, prompt.attachmentUriString)
        assertEquals("最初の質問", prompt.message)
        assertEquals("回答", reply.message)
        assertEquals(replyId, reply.messageID.toLong())
        assertTitle(chatId, "最初の質問", TitleSource.AUTO)
    }

    @Test
    fun `title write failure leaves the previous prompt and allows one assistant reply on retry`() = runTest {
        val chatId = newPlaceholder()
        repository.insert(Message(chatId = chatId, message = "既存の質問", isSendbyMe = true))
        val assistant = Message(chatId = chatId, message = "新しい回答", isSendbyMe = false)
        failTitleUpdates()
        val failed = runCatching { repository.insertAssistantMessageAndAutoTitleAndReturnId(assistant) }
        assertTrue(failed.exceptionOrNull() is SQLiteException)
        assertEquals("既存の質問", repository.getMessagesSnapshot(chatId).single().message)
        assertPlaceholder(chatId)

        allowTitleUpdates()
        val replyId = repository.insertAssistantMessageAndAutoTitleAndReturnId(assistant)
        val messages = repository.getMessagesSnapshot(chatId)
        assertEquals(listOf("既存の質問", "新しい回答"), messages.map(Message::message))
        assertEquals(replyId, messages.last().messageID.toLong())
        assertTitle(chatId, "既存の質問", TitleSource.AUTO)
    }

    @Test
    fun `cancellation during the title write rolls back the turn and allows retry`() = runTest {
        val chatId = newPlaceholder()
        val result = CompletableDeferred<Result<Long>>()
        val save = launch(start = CoroutineStart.LAZY) {
            result.complete(runCatching { repository.insertCompletedTurn(chatId, "質問です", "回答です") })
        }
        onQuery = { sql -> if (isTitleUpdate(sql)) save.cancel() }
        save.join()
        onQuery = {}

        assertTrue(result.await().exceptionOrNull() is CancellationException)
        assertTrue(repository.getMessagesSnapshot(chatId).isEmpty())
        assertPlaceholder(chatId)

        val replyId = repository.insertCompletedTurn(chatId, "質問です", "回答です")
        val messages = repository.getMessagesSnapshot(chatId)
        assertEquals(listOf("質問です", "回答です"), messages.map(Message::message))
        assertEquals(replyId, messages.last().messageID.toLong())
        assertTitle(chatId, "質問です", TitleSource.AUTO)
    }

    @Test
    fun `cancellation at the successful commit still returns the saved assistant ID`() = runTest {
        val chatId = newPlaceholder()
        val message = Message(chatId = chatId, message = "単独の回答", isSendbyMe = false)
        val result = CompletableDeferred<Result<Long>>()
        val save = launch(start = CoroutineStart.LAZY) {
            result.complete(runCatching { repository.insertAssistantMessageAndAutoTitleAndReturnId(message) })
        }
        var transactionDepth = 0
        var titleWriteStarted = false
        onQuery = { sql ->
            when {
                sql.startsWith("BEGIN ") -> { transactionDepth++ }
                isTitleUpdate(sql) -> { titleWriteStarted = true }
                // Room has marked the outer transaction successful before ending it.
                sql == "END TRANSACTION" -> {
                    transactionDepth--
                    if (transactionDepth == 0 && titleWriteStarted) save.cancel()
                }
                else -> Unit
            }
        }
        save.join()
        onQuery = {}

        assertTrue(save.isCancelled)
        assertEquals(repository.getMessagesSnapshot(chatId).single().messageID.toLong(), result.await().getOrThrow())
        assertTitle(chatId, "単独の回答", TitleSource.AUTO)
    }

    @Test
    fun `a concurrent manual rename wins over the initial automatic title`() = runTest {
        val chatId = newPlaceholder()
        val updatingTitle = CompletableDeferred<Unit>()
        val finishTitleUpdate = CountDownLatch(1)
        onQuery = { sql ->
            if (isTitleUpdate(sql)) {
                updatingTitle.complete(Unit)
                check(finishTitleUpdate.await(10, TimeUnit.SECONDS))
            }
        }
        val save = async { repository.insertCompletedTurn(chatId, "自動タイトル", "回答") }
        val replyId = try {
            updatingTitle.await()
            val rename = launch(start = CoroutineStart.UNDISPATCHED) {
                database.chatDao().insertChat(Chat(chatId = chatId, title = "手動タイトル", titleSource = TitleSource.MANUAL))
            }
            finishTitleUpdate.countDown()
            rename.join()
            save.await()
        } finally {
            finishTitleUpdate.countDown()
        }

        val messages = repository.getMessagesSnapshot(chatId)
        assertEquals(listOf("自動タイトル", "回答"), messages.map(Message::message))
        assertEquals(replyId, messages.last().messageID.toLong())
        assertTitle(chatId, "手動タイトル", TitleSource.MANUAL)
    }

    private suspend fun newPlaceholder(): Int = repository.newChat(Chat(title = "New chat", titleSource = TitleSource.TEMP))

    private suspend fun assertPlaceholder(chatId: Int) = assertTitle(chatId, "New chat", TitleSource.TEMP)

    private suspend fun assertTitle(chatId: Int, title: String, source: String) {
        val chat = requireNotNull(database.chatDao().getChatById(chatId))
        assertEquals(title, chat.title)
        assertEquals(source, chat.titleSource)
    }

    private fun failTitleUpdates() {
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_title_update BEFORE UPDATE OF title ON user_table
            BEGIN SELECT RAISE(ABORT, 'injected title update failure'); END
            """.trimIndent(),
        )
    }

    private fun allowTitleUpdates() {
        database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_title_update")
    }

    private fun isTitleUpdate(sql: String): Boolean = sql.trimStart().startsWith("UPDATE user_table")
}
