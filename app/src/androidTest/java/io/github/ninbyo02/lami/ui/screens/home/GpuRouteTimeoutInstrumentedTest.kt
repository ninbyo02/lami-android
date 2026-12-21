package io.github.ninbyo02.lami.ui.screens.home

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageErrorCode
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.repository.ChatRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GpuRouteTimeoutInstrumentedTest {
    @Test
    fun competingTimeoutsAndStopLeaveExactlyOneTerminalRoomRow() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        try {
            val repository = ChatRepository(database)
            val chatId = repository.newChat(Chat(title = "GPU timeout race"))
            val owners = listOf(GpuRouteCompletionOwner.OPERATION_TIMEOUT, GpuRouteCompletionOwner.WATCHDOG_TIMEOUT)
            for (owner in owners) {
                val messageId = repository.startResponse(chatId)
                val mutex = Mutex()
                val timeout = GpuRouteTimeoutController(messageId, mutex)
                var current = true
                val writeStarted = CompletableDeferred<Unit>()
                val allowWrite = CompletableDeferred<Unit>()
                val writer = launch {
                    assertTrue(timeout.claim(owner))
                    timeout.persistTimeout(owner, isCurrent = { current }) { id ->
                        writeStarted.complete(Unit)
                        allowWrite.await()
                        assertTrue(repository.failAssistantMessage(id, GPU_EXPERIMENTAL_TIMEOUT_MESSAGE))
                    }
                }
                writeStarted.await()
                val competingOwner = owners.single { it != owner }
                assertFalse(timeout.claim(competingOwner))
                current = false
                writer.cancel()
                val stop = async { mutex.withLock { repository.cancelAssistantMessage(messageId) } }
                allowWrite.complete(Unit)
                writer.join()
                assertFalse(stop.await())
                assertFalse(timeout.persistTimeout(competingOwner, isCurrent = { current }) { error("Late timeout write") })
                val failed = requireNotNull(repository.getMessageById(messageId))
                assertEquals(MessageStatus.FAILED, failed.status)
                assertEquals(MessageErrorCode.GENERATION_FAILED, failed.errorCode)
                assertEquals(GPU_EXPERIMENTAL_TIMEOUT_MESSAGE, failed.message)
                assertFalse(repository.updateGeneratingAssistantMessageContent(messageId, "late callback"))

                val cancelledId = repository.startResponse(chatId)
                val stoppedTimeout = GpuRouteTimeoutController(cancelledId, mutex)
                assertTrue(stoppedTimeout.claim(owner))
                assertTrue(mutex.withLock { repository.cancelAssistantMessage(cancelledId) })
                assertFalse(stoppedTimeout.persistTimeout(owner, isCurrent = { false }) { error("Stopped timeout write") })
                val cancelled = requireNotNull(repository.getMessageById(cancelledId))
                assertEquals(MessageStatus.CANCELLED, cancelled.status)
                assertEquals(MessageErrorCode.USER_CANCELLED, cancelled.errorCode)
            }
            val messages = repository.getMessages(chatId).first()
            assertEquals(4, messages.size)
            assertEquals(2, messages.count { it.status == MessageStatus.FAILED })
            assertEquals(2, messages.count { it.status == MessageStatus.CANCELLED })
        } finally {
            database.close()
        }
    }

    private suspend fun ChatRepository.startResponse(chatId: Int): Int {
        val id = insertAssistantMessageAndAutoTitleAndReturnId(
            Message(chatId = chatId, message = "", isSendbyMe = false, status = MessageStatus.PENDING),
        ).toInt()
        assertTrue(markAssistantMessageGenerating(id))
        return id
    }

    private fun GpuRouteTimeoutController.claim(owner: GpuRouteCompletionOwner): Boolean = when (owner) {
        GpuRouteCompletionOwner.OPERATION_TIMEOUT -> claimOperationTimeout()
        GpuRouteCompletionOwner.WATCHDOG_TIMEOUT -> claimWatchdogTimeout()
        GpuRouteCompletionOwner.RUN_RESULT -> error("Not a timeout owner")
    }
}
