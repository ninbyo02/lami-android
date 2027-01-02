package io.github.ninbyo02.lami.db.repository

import android.database.sqlite.SQLiteException
import androidx.room.withTransaction
import io.github.ninbyo02.lami.codex.CodexHtmlMessage
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.DisplayedChatRegistry
import io.github.ninbyo02.lami.db.dao.ChatDao
import io.github.ninbyo02.lami.db.dao.ChatLatestMessage
import io.github.ninbyo02.lami.db.dao.MessageDao
import io.github.ninbyo02.lami.db.dao.hasHistoryPreview
import io.github.ninbyo02.lami.db.entity.CALENDAR_HISTORY_SOURCE_PREFIX
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageErrorCode
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.entity.TitleSource
import io.github.ninbyo02.lami.task.saveTask
import io.github.ninbyo02.lami.utils.AutoTitleGenerator
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class ChatHistory(val rows: List<Message>, val recentBodies: Map<Message, String>)
internal data class DisplayedChatClaim(val chatId: Int, val previousChatId: Int?)

class ChatRepository private constructor(
    private val messageDao: MessageDao,
    private val chatDao: ChatDao,
    private val database: ChatDatabase?,
    private val chatsWithSpaceDrafts: suspend () -> Set<Int>,
) {
    constructor(
        database: ChatDatabase,
        chatsWithSpaceDrafts: suspend () -> Set<Int> = { emptySet() },
    ) : this(database.messageDao(), database.chatDao(), database, chatsWithSpaceDrafts)

    internal constructor(messageDao: MessageDao, chatDao: ChatDao) : this(messageDao, chatDao, null, { emptySet() })

    val allChats: Flow<List<Chat>> = chatDao.getAllChats()
    private val displayedChats = database?.displayedChats ?: DisplayedChatRegistry()

    fun getMessages(chatId: Int) = messageDao.observeHistoryPreviews(chatId)

    internal fun observeChatHistory(chatId: Int): Flow<ChatHistory> = flow {
        var previousBodies = emptyMap<Message, String>()
        getMessages(chatId).collect { rows ->
            // The newest turns need their final heights before the list positions them on screen.
            val recentBodies = rows.takeLast(4).filter { it.hasHistoryPreview() && it.status !in MessageStatus.IN_FLIGHT }
                .mapNotNull { row ->
                    val text = previousBodies[row] ?: try {
                        readHistoryBody(row.messageID)
                    } catch (_: SQLiteException) {
                        null
                    }
                    text?.let { row to it }
                }.toMap()
            previousBodies = recentBodies
            emit(ChatHistory(rows, recentBodies))
        }
    }

    suspend fun getMessagesSnapshot(chatId: Int): List<Message> = messageDao.getAllMessages(chatId).first()

    suspend fun readHistoryBody(messageId: Int): String? = messageDao.readHistoryBody(messageId)

    suspend fun getRecentModelMessages(chatId: Int, limit: Int, maxBodyBytes: Long = Long.MAX_VALUE): List<Message> =
        messageDao.getRecentModelMessages(chatId, limit, CALENDAR_HISTORY_SOURCE_PREFIX, maxBodyBytes)

    suspend fun getLatestMessagesByChatIds(chatIds: List<Int>): List<ChatLatestMessage> {
        if (chatIds.isEmpty()) {
            return emptyList()
        }
        return messageDao.getLatestMessagesByChatIds(chatIds)
    }

    suspend fun newChat(chat: Chat): Int = displayedChats.mutex.withLock {
        chatDao.insertChat(chat).toInt()
    }

    internal suspend fun getOrCreateCodexConversation(chatId: Int) =
        database?.codexConversationDao()?.getOrCreate(chatId)

    internal suspend fun createDisplayedChat(chat: Chat, owner: Any): DisplayedChatClaim = displayedChats.mutex.withLock {
        val chatId = chatDao.insertChat(chat).toInt()
        DisplayedChatClaim(chatId, displayedChats.owners.put(owner, chatId))
    }

    internal suspend fun retainDisplayedChat(owner: Any, chatId: Int): DisplayedChatClaim? = displayedChats.mutex.withLock {
        if (chatDao.getChatById(chatId) == null) return@withLock null
        DisplayedChatClaim(chatId, displayedChats.owners.put(owner, chatId))
    }

    internal suspend fun releaseDisplayedChat(owner: Any): Int? = displayedChats.mutex.withLock {
        displayedChats.owners.remove(owner)?.takeUnless { it in displayedChats.owners.values }
    }

    internal suspend fun awaitChatDeletion(chatId: Int) {
        allChats.map { chats -> chats.none { it.chatId == chatId } }.first { it }
    }

    suspend fun deleteChat(chat: Chat) {
        deleteAndDetach { chatDao.deleteChat(chat) }
    }


    suspend fun deleteChatIfStillEmptyTempPlaceholder(chatId: Int): Boolean = displayedChats.mutex.withLock {
        if (chatId in displayedChats.owners.values || chatId in chatsWithSpaceDrafts()) {
            return@withLock false
        }
        val deletedRows = deleteAndDetach {
            chatDao.deleteChatIfStillEmptyTempPlaceholder(chatId, TitleSource.TEMP)
        }
        deletedRows == 1
    }

    suspend fun cleanupEmptyTempPlaceholderChats(): Int = displayedChats.mutex.withLock {
        val retainedChats = chatsWithSpaceDrafts() + displayedChats.owners.values
        deleteAndDetach {
            if (retainedChats.isEmpty()) {
                chatDao.deleteEmptyTempPlaceholderChats(expectedSource = TitleSource.TEMP)
            } else {
                allChats.first().count { chat ->
                    chat.titleSource == TitleSource.TEMP && chat.chatId !in retainedChats &&
                        chatDao.deleteChatIfStillEmptyTempPlaceholder(chat.chatId, TitleSource.TEMP) == 1
                }
            }
        }
    }

    private suspend fun <T> deleteAndDetach(delete: suspend () -> T): T {
        val db = database ?: return delete()
        return db.withTransaction {
            val result = delete()
            val tasks = db.taskDao()
            val now = System.currentTimeMillis()
            for (task in tasks.tasksWithDeletedChat()) {
                tasks.saveTask(task.copy(chatId = null), now, "task.chat_detached", "CHAT_DELETED")
            }
            result
        }
    }

    suspend fun insert(message: Message) {
        messageDao.insertMessage(message)
    }

    suspend fun insertCompletedTurn(
        chatId: Int,
        prompt: String,
        reply: String,
        imageUri: String? = null,
        replySourceSummary: String? = null,
    ): Long = saveWithTitle {
        val insertedId = messageDao.insertCompletedTurn(
            Message(chatId = chatId, message = prompt, isSendbyMe = true, attachmentUriString = imageUri),
            Message(chatId = chatId, message = reply, isSendbyMe = false, localSourceSummary = replySourceSummary),
        )
        autoTitleFromHistory(chatId)
        insertedId
    }

    suspend fun getMessageById(messageId: Int): Message? {
        return messageDao.getMessageById(messageId)
    }

    suspend fun updateMessage(message: Message) {
        messageDao.updateMessage(message)
        titleChatFromCodexHtml(message)
    }

    suspend fun markAssistantMessageGenerating(
        messageId: Int,
        updatedAtEpochMs: Long = System.currentTimeMillis(),
    ): Boolean = transitionAssistantMessage(
        messageId = messageId,
        expectedStatuses = listOf(MessageStatus.PENDING),
        newStatus = MessageStatus.GENERATING,
        errorCode = null,
        updatedAtEpochMs = updatedAtEpochMs,
    )

    suspend fun completeAssistantMessage(
        messageId: Int,
        message: String,
        updatedAtEpochMs: Long = System.currentTimeMillis(),
        originalResponse: String? = null,
    ): Boolean {
        return messageDao.completeInFlightAssistantMessage(
            messageId = messageId,
            message = message,
            updatedAtEpochMs = updatedAtEpochMs,
            originalResponse = originalResponse,
        ) == 1
    }

    suspend fun cancelAssistantMessage(
        messageId: Int,
        updatedAtEpochMs: Long = System.currentTimeMillis(),
    ): Boolean = transitionAssistantMessage(
        messageId = messageId,
        expectedStatuses = MessageStatus.IN_FLIGHT.toList(),
        newStatus = MessageStatus.CANCELLED,
        errorCode = MessageErrorCode.USER_CANCELLED,
        updatedAtEpochMs = updatedAtEpochMs,
    )

    suspend fun failAssistantMessage(
        messageId: Int,
        message: String? = null,
        errorCode: String = MessageErrorCode.GENERATION_FAILED,
        updatedAtEpochMs: Long = System.currentTimeMillis(),
    ): Boolean {
        return messageDao.failInFlightAssistantMessage(
            messageId = messageId,
            message = message,
            errorCode = errorCode.ifBlank { MessageErrorCode.GENERATION_FAILED },
            updatedAtEpochMs = updatedAtEpochMs,
        ) == 1
    }

    suspend fun updateGeneratingAssistantMessageContent(
        messageId: Int,
        message: String,
        updatedAtEpochMs: Long = System.currentTimeMillis(),
    ): Boolean {
        return messageDao.updateAssistantMessageContentIfStatus(
            messageId = messageId,
            expectedStatus = MessageStatus.GENERATING,
            message = message,
            updatedAtEpochMs = updatedAtEpochMs,
        ) == 1
    }

    suspend fun interruptInFlightAssistantMessagesAfterRestart(
        processStartedAtEpochMs: Long,
        updatedAtEpochMs: Long = System.currentTimeMillis(),
    ): Int {
        return messageDao.interruptInFlightAssistantMessagesAfterRestart(
            processStartedAtEpochMs = processStartedAtEpochMs,
            updatedAtEpochMs = updatedAtEpochMs,
        )
    }

    private suspend fun transitionAssistantMessage(
        messageId: Int,
        expectedStatuses: List<String>,
        newStatus: String,
        errorCode: String?,
        updatedAtEpochMs: Long,
    ): Boolean {
        return messageDao.transitionAssistantMessageStatus(
            messageId = messageId,
            expectedStatuses = expectedStatuses,
            newStatus = newStatus,
            errorCode = errorCode,
            updatedAtEpochMs = updatedAtEpochMs,
        ) == 1
    }

    suspend fun insertAssistantMessageAndAutoTitleAndReturnId(message: Message): Long {
        require(!message.isSendbyMe) {
            "insertAssistantMessageAndAutoTitleAndReturnId accepts assistant messages only"
        }
        return saveWithTitle {
            val insertedId = messageDao.insertMessageAndReturnId(message)
            if (!titleChatFromCodexHtml(message)) autoTitleFromHistory(message.chatId)
            insertedId
        }
    }

    private suspend fun saveWithTitle(save: suspend () -> Long): Long {
        val db = database ?: return save()
        val caller = currentCoroutineContext()
        caller.ensureActive()
        // Check for cancellation before the write and at the commit boundary.
        // After that boundary, let Room return the committed ID so the caller can acknowledge the save.
        return withContext(NonCancellable) {
            db.withTransaction {
                caller.ensureActive()
                val insertedId = save()
                caller.ensureActive()
                insertedId
            }
        }
    }

    private suspend fun titleChatFromCodexHtml(message: Message): Boolean {
        if (message.isSendbyMe || message.status != MessageStatus.COMPLETED) return false
        val fileName = CodexHtmlMessage.decode(message.codexHtmlManifest)
            ?.artifacts?.firstOrNull()?.fileName ?: return false
        val chat = chatDao.getChatById(message.chatId) ?: return true
        if (chat.titleSource == TitleSource.TEMP || chat.titleSource == TitleSource.AUTO) {
            chatDao.updateChatTitle(chat.chatId, fileName, TitleSource.CODEX_HTML, chat.titleSource)
        }
        return true
    }

    private suspend fun autoTitleFromHistory(chatId: Int) {
        val chat = chatDao.getChatById(chatId) ?: return
        if (chat.titleSource != TitleSource.TEMP) return

        val seedMessage = messageDao.getFirstUserMessage(chatId)?.message
            ?: messageDao.getFirstNonEmptyMessage(chatId)?.message

        val generatedTitle = AutoTitleGenerator.generateTitle(seedMessage)
        chatDao.updateChatTitle(
            chatId = chatId,
            title = generatedTitle,
            newSource = TitleSource.AUTO,
            expectedSource = TitleSource.TEMP
        )
    }

    suspend fun insertAssistantMessageAndAutoTitle(message: Message) {
        insertAssistantMessageAndAutoTitleAndReturnId(message)
    }

    suspend fun delete(message: Message) {
        messageDao.deleteMessage(message)
    }

}
