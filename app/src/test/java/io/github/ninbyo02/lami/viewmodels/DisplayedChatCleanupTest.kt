package io.github.ninbyo02.lami.viewmodels

import androidx.lifecycle.viewModelScope
import androidx.room.Room
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.TitleSource
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
@OptIn(ExperimentalCoroutinesApi::class)
class DisplayedChatCleanupTest {
    private val dispatcher = StandardTestDispatcher()
    private val placeholder = Chat(title = "New chat", titleSource = TitleSource.TEMP)

    @Before fun setMain() = Dispatchers.setMain(dispatcher)
    @After fun resetMain() = Dispatchers.resetMain()

    @Test fun aNewDisplayedChatSurvivesTheCleanupDeadlineAndAcceptsMessages() = runTest(dispatcher) {
        withModel { model, database ->
            val abandonedId = database.chatDao().insertChat(placeholder).toInt()
            val displayedId = model.insertChatAndReturnId(placeholder, displayOwner = Any())
            assertNull(database.chatDao().getChatById(abandonedId))
            assertNotNull(database.chatDao().getChatById(displayedId))

            // Even a second repository on the same database must honor the screen's claim.
            val cleanup = ChatRepository(database)
            assertEquals(0, cleanup.cleanupEmptyTempPlaceholderChats())
            assertFalse(cleanup.deleteChatIfStillEmptyTempPlaceholder(displayedId))

            advanceTimeBy(600_001)
            runCurrent()

            model.insertMessage(Message(chatId = displayedId, message = "こんにちは", isSendbyMe = true))
            assertEquals("こんにちは", database.messageDao().getAllMessages(displayedId).first().single().message)
        }
    }

    @Test fun creationAndConcurrentCleanupCannotRemoveTheDisplayedChat() = runTest(dispatcher) {
        withModel { model, database ->
            val cleanup = ChatRepository(database)
            val owner = Any()
            repeat(10) {
                val creating = async { model.insertChatAndReturnId(placeholder, displayOwner = owner) }
                val cleaning = async { cleanup.cleanupEmptyTempPlaceholderChats() }
                val displayedId = creating.await()
                cleaning.await()

                assertNotNull(database.chatDao().getChatById(displayedId))
                model.insertMessage(Message(chatId = displayedId, message = "こんにちは", isSendbyMe = true))
                assertEquals(1, database.messageDao().countMessages(displayedId))
            }
        }
    }

    @Test fun aChatRemovedByAnOlderBuildCanBeRecoveredWithoutReusingTheId() = runTest(dispatcher) {
        withModel { model, database ->
            val expiredId = database.chatDao().insertChat(placeholder).toInt()
            assertTrue(ChatRepository(database).deleteChatIfStillEmptyTempPlaceholder(expiredId))

            val owner = Any()
            assertFalse(model.retainDisplayedChat(owner, expiredId))
            val replacementId = model.insertChatAndReturnId(placeholder, displayOwner = owner)
            assertTrue(replacementId > expiredId)
            model.insertCompletedTurn(replacementId, "こんにちは", "こんにちは！")

            assertNull(database.chatDao().getChatById(expiredId))
            assertEquals(2, database.messageDao().countMessages(replacementId))
            database.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { cursor ->
                assertFalse(cursor.moveToFirst())
            }
        }
    }

    @Test fun restoredAndReopenedChatsRemainProtectedUntilTheLastScreenLeaves() = runTest(dispatcher) {
        withModel { model, database ->
            val restoredId = database.chatDao().insertChat(placeholder).toInt()
            val abandonedId = database.chatDao().insertChat(placeholder).toInt()
            val originalOwner = Any()
            assertTrue(model.retainDisplayedChat(originalOwner, restoredId))
            assertNull(database.chatDao().getChatById(abandonedId))
            model.chats.first { chats -> chats.any { it.chatId == restoredId } }

            model.releaseDisplayedChat(originalOwner).join()
            advanceTimeBy(300_000)
            val reopenedOwner = Any()
            assertTrue(model.retainDisplayedChat(reopenedOwner, restoredId))
            val secondOwner = Any()
            assertTrue(model.retainDisplayedChat(secondOwner, restoredId))
            model.releaseDisplayedChat(reopenedOwner).join()

            advanceTimeBy(600_001)
            runCurrent()
            assertNotNull(database.chatDao().getChatById(restoredId))

            model.releaseDisplayedChat(secondOwner).join()
            advanceTimeBy(600_001)
            runCurrent()
            model.chats.first { chats -> chats.none { it.chatId == restoredId } }
            assertNull(database.chatDao().getChatById(restoredId))
            assertFalse(model.retainDisplayedChat(originalOwner, restoredId))

            val replacementId = model.insertChatAndReturnId(placeholder, displayOwner = originalOwner)
            model.insertMessage(Message(chatId = replacementId, message = "再開", isSendbyMe = true))
            assertEquals(1, database.messageDao().countMessages(replacementId))
        }
    }

    private suspend fun withModel(block: suspend (OllamaViewModel, ChatDatabase) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        val database = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).allowMainThreadQueries().build()
        val appDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val model = OllamaViewModel(
            ChatRepository(database), ModelPreferenceRepository(appDatabase.modelPreferenceDao()),
            SettingsPreferences(context), null, MutableStateFlow(""), shouldAutoLoadModels = false,
        )
        try {
            block(model, database)
        } finally {
            model.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            appDatabase.close()
            database.close()
        }
    }
}
