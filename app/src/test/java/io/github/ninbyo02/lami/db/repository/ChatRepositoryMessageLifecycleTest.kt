package io.github.ninbyo02.lami.db.repository

import androidx.room.Room
import io.github.ninbyo02.lami.codex.CodexHtmlMessage
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.dao.CHAT_HISTORY_PREVIEW_LENGTH
import io.github.ninbyo02.lami.db.entity.CALENDAR_HISTORY_SOURCE_PREFIX
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageErrorCode
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.entity.TitleSource
import io.github.ninbyo02.lami.sesame.SesameOperationOutcome
import io.github.ninbyo02.lami.sesame.SesameResultCardMetadata
import io.github.ninbyo02.lami.sesame.sesameResultCardMetadata
import io.github.ninbyo02.lami.ui.screens.home.LocalRouteDiagnosticContext
import io.github.ninbyo02.lami.ui.screens.home.LocalRouteDiagnosticFlags
import io.github.ninbyo02.lami.ui.screens.home.appendStreamingChunk
import io.github.ninbyo02.lami.ui.screens.home.buildFinalizedStreamingResponseForPersist
import io.github.ninbyo02.lami.ui.screens.home.buildLocalRouteDiagnosticTrace
import io.github.ninbyo02.lami.viewmodels.buildRemoteChatMessages
import io.github.ninbyo02.lami.viewmodels.remoteChatHistoryByteLimit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ChatRepositoryMessageLifecycleTest {
    private lateinit var database: ChatDatabase
    private lateinit var repository: ChatRepository

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            ChatDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        repository = ChatRepository(database)
        runBlocking {
            repository.newChat(Chat(chatId = 1, title = "Test chat"))
            repository.newChat(Chat(chatId = 2, title = "Other chat"))
        }
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `only the saved SESAME reply carries its card after another turn`() = runTest {
        val card = SesameResultCardMetadata(SesameOperationOutcome.CONFIRMED, "test-registration")
        val reply = "「玄関」の解錠状態を確認しました。"
        val id = repository.insertCompletedTurn(1, "玄関を開けて", reply, replySourceSummary = card.encode()).toInt()
        repository.insertCompletedTurn(1, "こんにちは", reply)

        val rows = repository.observeChatHistory(1).first().rows
        assertEquals(listOf(id), rows.filter { it.sesameResultCardMetadata() != null }.map { it.messageID })
        val receipt = rows.single { it.messageID == id }
        assertEquals(reply, receipt.message)
        assertEquals(card, receipt.sesameResultCardMetadata())
    }

    @Test
    fun `verified HTML titles an automatic chat once and survives in the saved message`() = runTest {
        fun manifest(path: String) = CodexHtmlMessage.encode(
            "http://pc.test:18081/v1/",
            JSONArray().put(JSONObject().put("id", "a".repeat(32)).put("path", path).put("version", 1)),
        )

        val chat = repository.newChat(Chat(title = "New chat", titleSource = TitleSource.TEMP))
        repository.insert(Message(chatId = chat, message = "ゲームを作って", isSendbyMe = true))
        val draft = Message(chatId = chat, message = "", isSendbyMe = false, status = MessageStatus.GENERATING)
        val draftId = repository.insertAssistantMessageAndAutoTitleAndReturnId(draft).toInt()
        assertEquals(TitleSource.AUTO, database.chatDao().getChatById(chat)?.titleSource)

        assertTrue(repository.completeAssistantMessage(draftId, "保存しました。"))
        val verified = requireNotNull(repository.getMessageById(draftId))
            .copy(codexHtmlManifest = manifest("games/落ちもの.html"))
        repository.updateMessage(verified)
        assertEquals("落ちもの.html", database.chatDao().getChatById(chat)?.title)
        assertEquals(TitleSource.CODEX_HTML, database.chatDao().getChatById(chat)?.titleSource)
        assertEquals(verified.codexHtmlManifest, repository.getMessages(chat).first().last().codexHtmlManifest)
        repository.updateMessage(verified.copy(codexHtmlManifest = manifest("another.html")))
        assertEquals("落ちもの.html", database.chatDao().getChatById(chat)?.title)

        val manual = repository.newChat(Chat(title = "手で付けた名前", titleSource = TitleSource.MANUAL))
        repository.insertAssistantMessageAndAutoTitleAndReturnId(verified.copy(chatId = manual, messageID = 0))
        assertEquals("手で付けた名前", database.chatDao().getChatById(manual)?.title)
    }

    @Test
    fun `completing a large response updates history without loading every body`() = runTest {
        val prefix = "```html\n<img src=\"data:image/png;base64,"
        val longReply = prefix + "A".repeat(262_142 - prefix.length) + "🍀" + "A".repeat(2_538_000) + "\">\n```"
        val olderId = repository.insertAssistantMessageAndAutoTitleAndReturnId(
            Message(chatId = 1, message = longReply, isSendbyMe = false),
        ).toInt()
        val newId = repository.insertAssistantMessageAndAutoTitleAndReturnId(
            Message(chatId = 1, message = longReply, isSendbyMe = false, status = MessageStatus.GENERATING),
        ).toInt()
        assertEquals(longReply, repository.getMessageById(newId)?.message)

        val history = repository.getMessages(1).onEach { rows ->
            if (rows.last().status == MessageStatus.GENERATING) {
                assertTrue(repository.completeAssistantMessage(newId, longReply))
            }
        }.take(2).toList()

        assertEquals(listOf(olderId, newId), history.last().map(Message::messageID))
        assertEquals(listOf(CHAT_HISTORY_PREVIEW_LENGTH + 1, CHAT_HISTORY_PREVIEW_LENGTH + 1), history.last().map { it.message.length })
        assertEquals(MessageStatus.COMPLETED, history.last().last().status)
        assertEquals(longReply, repository.getMessageById(newId)?.message)
        assertEquals(longReply, repository.readHistoryBody(olderId))
        assertEquals(longReply, repository.readHistoryBody(newId))
        val displayHistory = repository.observeChatHistory(1).first()
        assertEquals(longReply, displayHistory.recentBodies[displayHistory.rows.last()])
        assertTrue(repository.getLatestMessagesByChatIds(listOf(1)).single().message.length <= 256)
    }

    @Test
    fun `local streaming traces show lengths and history returns the full answer`() = runTest {
        val first = "LOCAL_REPLY_BEGIN 日本語の長文🍀\n"
        val last = "あ".repeat(CHAT_HISTORY_PREVIEW_LENGTH) + " LOCAL_REPLY_END"
        val trace = mutableListOf<String>()
        val response = StringBuilder()
        appendStreamingChunk(response, first, appendTrace = { trace += it })
        appendStreamingChunk(response, last, appendTrace = { trace += it })

        val reply = buildFinalizedStreamingResponseForPersist(response.toString())
        assertEquals(first + last, reply)
        assertTrue(trace.any { "len=" in it && "newlines=" in it })
        assertFalse(trace.any { "LOCAL_REPLY" in it || "日本語の長文" in it })

        val gpuTrace = buildLocalRouteDiagnosticTrace(
            stage = "generate_streaming_completed",
            context = LocalRouteDiagnosticContext(
                selectedModelName = "fixture",
                selectedModelFile = "fixture.litertlm",
                preferredBackend = "GPU",
                npuStandardRouteMode = "OFF",
                effectiveNpuStandardRouteMode = "OFF",
                shouldEnterNpuS1 = false,
                localRouteEntered = true,
                normalChatNativeRouteBlocked = false,
                blockedReason = "none",
                modelKind = "generic_litertlm",
                baselineRole = "fixture",
                genericModelCpuBaseline = false,
            ),
            flags = LocalRouteDiagnosticFlags(
                gpuCallbackLastTextHead = first,
                gpuCallbackExceptionMessage = first,
                gpuOutputRawCallbackTextHead = first,
                gpuOutputFinalAssistantTextLength = reply.length,
                gpuOutputFinalAssistantTextTail = "LOCAL_REPLY_END",
                gpuCallbackFirstChunksArtifact = "chunk_001 len=${first.length} text=\"LOCAL_REPLY_BEGIN 日本語の長文\"",
            ),
        )
        assertTrue(gpuTrace.contains("gpu_output_final_assistant_text_length=${reply.length}"))
        assertFalse(gpuTrace.contains("LOCAL_REPLY"))

        val id = repository.insertAssistantMessageAndAutoTitleAndReturnId(
            Message(chatId = 1, message = "", isSendbyMe = false, status = MessageStatus.GENERATING),
        ).toInt()
        assertTrue(repository.completeAssistantMessage(id, reply))
        assertEquals(reply, repository.readHistoryBody(id))
    }

    @Test
    fun `original response survives completion without entering bounded history queries`() = runTest {
        val original = "x".repeat(262_142) + "🍀" + "あ".repeat(800_000)
        val id = repository.insertAssistantMessageAndAutoTitleAndReturnId(
            Message(chatId = 1, message = "", isSendbyMe = false, status = MessageStatus.GENERATING),
        ).toInt()

        assertTrue(repository.completeAssistantMessage(id, "final", originalResponse = original))
        assertFalse(repository.completeAssistantMessage(id, "stale", originalResponse = "stale"))
        assertEquals(null, repository.getMessages(1).first().single().originalResponse)
        assertEquals(null, repository.getRecentModelMessages(1, 10).single().originalResponse)
        val saved = requireNotNull(repository.getMessageById(id))
        assertEquals("final", saved.message)
        assertEquals(original, saved.originalResponse)
        repository.updateMessage(saved.copy(localSourceSummary = "metadata"))
        assertEquals(original, repository.getMessageById(id)?.originalResponse)
    }

    @Test
    fun `inference only loads the latest eligible chat rows in order`() = runTest {
        repository.insert(Message(chatId = 1, message = "old", isSendbyMe = true))
        repository.insert(Message(chatId = 1, message = "latest prompt", isSendbyMe = true))
        val longReply = "A".repeat(CHAT_HISTORY_PREVIEW_LENGTH + 100)
        repository.insert(Message(chatId = 1, message = longReply, isSendbyMe = false))
        repository.insert(Message(chatId = 1, message = "\u3000\t\n", isSendbyMe = true))
        repository.insert(Message(chatId = 1, message = "draft", isSendbyMe = false, status = MessageStatus.GENERATING))
        repository.insert(Message(chatId = 1, message = "calendar", isSendbyMe = false, localSourceSummary = CALENDAR_HISTORY_SOURCE_PREFIX))
        repository.insert(Message(chatId = 2, message = "other conversation", isSendbyMe = true))

        assertEquals(listOf("latest prompt", longReply), repository.getRecentModelMessages(1, 2).map(Message::message))
    }

    @Test
    fun `oversized history is still a context boundary and its full text stays available`() = runTest {
        repository.insert(Message(chatId = 1, message = "Original prompt", isSendbyMe = true))
        val fullReply = "あ".repeat(950_000)
        val replyId = repository.insertAssistantMessageAndAutoTitleAndReturnId(
            Message(chatId = 1, message = fullReply, isSendbyMe = false),
        ).toInt()
        val maxBytes = remoteChatHistoryByteLimit(8_192)
        val history = repository.getRecentModelMessages(1, 24, maxBytes)
        assertEquals(fullReply.toByteArray().copyOf(maxBytes.toInt()).toString(Charsets.UTF_8), history.last().message)
        assertEquals(listOf("Continue"), buildRemoteChatMessages(history, "Continue", inputTokenBudget = 8_192).map { it.content })
        assertEquals(fullReply, repository.getMessageById(replyId)?.message)
    }

    @Test
    fun `cancel preserves partial text and rejects stale completion`() = runTest {
        val id = repository.insertAssistantMessageAndAutoTitleAndReturnId(
            Message(
                chatId = 1,
                message = "",
                isSendbyMe = false,
                status = MessageStatus.PENDING,
                createdAtEpochMs = 100L,
                updatedAtEpochMs = 100L,
            ),
        ).toInt()

        assertTrue(repository.markAssistantMessageGenerating(id, updatedAtEpochMs = 200L))
        assertTrue(
            repository.updateGeneratingAssistantMessageContent(
                messageId = id,
                message = "partial answer",
                updatedAtEpochMs = 300L,
            ),
        )
        assertTrue(repository.cancelAssistantMessage(id, updatedAtEpochMs = 400L))
        assertFalse(
            repository.completeAssistantMessage(
                messageId = id,
                message = "stale final answer",
                updatedAtEpochMs = 500L,
            ),
        )

        val saved = repository.getMessageById(id)!!
        assertEquals("partial answer", saved.message)
        assertEquals(MessageStatus.CANCELLED, saved.status)
        assertEquals(MessageErrorCode.USER_CANCELLED, saved.errorCode)
        assertEquals(400L, saved.updatedAtEpochMs)
    }

    @Test
    fun `failure uses a stable default error code and stays terminal`() = runTest {
        val id = repository.insertAssistantMessageAndAutoTitleAndReturnId(
            Message(
                chatId = 1,
                message = "partial",
                isSendbyMe = false,
                status = MessageStatus.GENERATING,
            ),
        ).toInt()

        assertTrue(
            repository.failAssistantMessage(
                messageId = id,
                message = "Generation failed",
                errorCode = "",
                updatedAtEpochMs = 600L,
            ),
        )
        assertFalse(repository.cancelAssistantMessage(id, updatedAtEpochMs = 700L))

        val saved = repository.getMessageById(id)!!
        assertEquals("Generation failed", saved.message)
        assertEquals(MessageStatus.FAILED, saved.status)
        assertEquals(MessageErrorCode.GENERATION_FAILED, saved.errorCode)
        assertEquals(600L, saved.updatedAtEpochMs)
    }

    @Test
    fun `cancel wins against delayed failure and completion`() = runTest {
        val id = repository.insertAssistantMessageAndAutoTitleAndReturnId(
            Message(
                chatId = 1,
                message = "partial answer",
                isSendbyMe = false,
                status = MessageStatus.GENERATING,
                createdAtEpochMs = 100L,
                updatedAtEpochMs = 200L,
            ),
        ).toInt()

        assertTrue(repository.cancelAssistantMessage(id, updatedAtEpochMs = 300L))
        assertFalse(
            repository.failAssistantMessage(
                messageId = id,
                message = "late server error",
                updatedAtEpochMs = 400L,
            ),
        )
        assertFalse(
            repository.completeAssistantMessage(
                messageId = id,
                message = "late final answer",
                updatedAtEpochMs = 500L,
            ),
        )

        val saved = repository.getMessageById(id)!!
        assertEquals("partial answer", saved.message)
        assertEquals(MessageStatus.CANCELLED, saved.status)
        assertEquals(MessageErrorCode.USER_CANCELLED, saved.errorCode)
        assertEquals(300L, saved.updatedAtEpochMs)
    }

    @Test
    fun `restart recovery respects process start cutoff`() = runTest {
        val oldId = repository.insertAssistantMessageAndAutoTitleAndReturnId(
            Message(
                chatId = 1,
                message = "old partial",
                isSendbyMe = false,
                status = MessageStatus.GENERATING,
                updatedAtEpochMs = 100L,
            ),
        ).toInt()
        val newId = repository.insertAssistantMessageAndAutoTitleAndReturnId(
            Message(
                chatId = 1,
                message = "new partial",
                isSendbyMe = false,
                status = MessageStatus.GENERATING,
                updatedAtEpochMs = 300L,
            ),
        ).toInt()

        assertEquals(
            1,
            repository.interruptInFlightAssistantMessagesAfterRestart(
                processStartedAtEpochMs = 200L,
                updatedAtEpochMs = 400L,
            ),
        )
        assertEquals(MessageStatus.INTERRUPTED, repository.getMessageById(oldId)!!.status)
        assertEquals(MessageStatus.GENERATING, repository.getMessageById(newId)!!.status)
    }
}
