package io.github.ninbyo02.lami.viewmodels

import android.media.MediaFormat
import android.net.Uri
import android.provider.Settings
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.UiState
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.api.SERVER_SELECTION_REQUIRED_MESSAGE
import androidx.room.Room
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.repository.BaseUrlProvider
import io.github.ninbyo02.lami.skills.AgentSkillParser
import io.github.ninbyo02.lami.skills.web.WebSearchContext
import io.github.ninbyo02.lami.skills.web.WebSearchSkill
import io.github.ninbyo02.lami.skills.web.WebSearchHit
import io.github.ninbyo02.lami.skills.web.WebSearchSnapshot
import io.github.ninbyo02.lami.skills.web.WebSearchSource
import io.github.ninbyo02.lami.skills.web.WebSearchBodyStatus
import io.github.ninbyo02.lami.tts.WEB_SEARCH_SOURCE_DELIMITER
import io.github.ninbyo02.lami.ui.screens.home.AssistantMessageLifecycleCoordinator
import io.github.ninbyo02.lami.ui.screens.home.LIVE_CONVERSATION_INSTRUCTIONS
import io.github.ninbyo02.lami.ui.screens.home.NaturalConversationPolicy
import io.github.ninbyo02.lami.ui.screens.home.LIVE_SPECIFICATION_INSTRUCTIONS
import io.github.ninbyo02.lami.ui.screens.home.OllamaViewModelAssistantMessageLifecycleStore
import io.github.ninbyo02.lami.ui.screens.home.buildFinalizedStreamingResponseForPersist
import io.github.ninbyo02.lami.ui.screens.home.createAssistantMessage
import io.github.ninbyo02.lami.ui.screens.home.liveAudioOnlyPrompt
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import io.github.ninbyo02.lami.ui.text.MarkdownStreamingMode
import io.github.ninbyo02.lami.util.AUTHENTICATED_HTTPS_REQUIRED
import androidx.lifecycle.viewModelScope
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import io.github.ninbyo02.lami.db.dao.ChatDao
import io.github.ninbyo02.lami.db.dao.ChatMessageRow
import io.github.ninbyo02.lami.db.dao.ChatLatestMessage
import io.github.ninbyo02.lami.db.dao.MessageDao
import io.github.ninbyo02.lami.db.dao.ModelPreferenceDao
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.SelectedModel
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.LemonadeAutoUnloadMode
import io.github.ninbyo02.lami.ui.screens.settings.PendingLemonadeAutoUnload
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.model.ContextWindowFetchState
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class OllamaViewModelConnectionFailureTest {
    private val dispatcher: TestDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private suspend fun closeModel(model: OllamaViewModel?) {
        model?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
    }

    @Test
    fun defaultMarkdownPreservesCodeAcrossOllamaChunks() = runTest(dispatcher) {
        assertOllamaMarkdownPreserved(MarkdownStreamingMode.LAMI_RECOVERY_V1, "Before\\nexample", "After\\ninline")
    }

    @Test
    fun storedEdgeGalleryModePreservesCodeAcrossOllamaChunks() = runTest(dispatcher) {
        // Release uses the default Markdown mode for this saved developer setting.
        val proseNewline = if (BuildConfig.DEBUG) "\n" else "\\n"
        assertOllamaMarkdownPreserved(
            MarkdownStreamingMode.EDGE_GALLERY_COMPAT,
            "Before${proseNewline}example",
            "After${proseNewline}inline",
        )
    }

    private suspend fun TestScope.assertOllamaMarkdownPreserved(
        mode: MarkdownStreamingMode,
        expectedOpening: String,
        expectedClosing: String,
    ) {
        val openingChunks = listOf("Before\\", "nexample\n")
        val codeChunks = listOf(
            "`", "```python\r", "\n",
            "def example():\r\n",
            "    ", "label = \"a=b,1,2 # literal\"\r\n",
            "    ", "return label + \"\\n\" + \"\\", "n\"\r", "\n",
            "```", "`\r\n",
            "~", "~~~javascript\n",
            "const example = `\n",
            "~~~\n",
            "literal \\n inside the template`;\n",
            "const pattern = /\\n/g;\n",
            "~~", "~~\n",
        )
        val inlineCode = " ``split('\\n')``.\n"
        val closingChunks = listOf("After\\", "ninline", " ``split('\\", "n')``.\n")
        val checkpoint = "Streaming checkpoint.\n"
        val expectedPartial = "$expectedOpening\n${codeChunks.joinToString("")}$checkpoint"
        val expectedFinal = expectedPartial + expectedClosing + inlineCode
        val rawReply = (openingChunks + codeChunks + checkpoint + closingChunks).joinToString("")
        val request = CompletableDeferred<JSONObject>()
        val finish = CountDownLatch(1)
        LocalStreamingChatServer(nativeChat = { body, output ->
            request.complete(body)
            fun writeChunk(text: String, done: Boolean = false) {
                val chunk = JSONObject().put("message", JSONObject().put("content", text)).put("done", done)
                output.appendLine(chunk.toString())
            }
            (openingChunks + codeChunks + checkpoint).forEach { writeChunk(it) }
            output.flush()
            check(finish.await(15, TimeUnit.SECONDS))
            closingChunks.dropLast(1).forEach { writeChunk(it) }
            writeChunk(closingChunks.last(), done = true)
        }).use { server ->
            val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ChatDatabase::class.java)
                .allowMainThreadQueries().build()
            try {
                val repository = ChatRepository(database.messageDao(), database.chatDao())
                val chatId = repository.newChat(Chat(title = "Ollama Markdown fixture"))
                withReplyLoggingModel(server.url, RemoteProvider.OLLAMA, repository, mode) { vm ->
                    val coordinator = AssistantMessageLifecycleCoordinator(OllamaViewModelAssistantMessageLifecycleStore(vm))
                    val prompt = "Return sample code"
                    val generation = async {
                        vm.sendPrompt(prompt, "fixture-model", chatId = chatId, includeHistory = false)
                    }
                    val (partialText, pendingId) = try {
                        val state = withContext(Dispatchers.IO) {
                            withTimeout(10_000) {
                                vm.uiState.first {
                                    it is UiState.Error || it is UiState.Streaming && checkpoint.trimEnd() in it.partialText
                                }
                            }
                        }
                        val streaming = state as UiState.Streaming
                        val pending = coordinator.upsertPlaceholder(
                            existingMessageId = null,
                            placeholderPayload = createAssistantMessage(chatId, streaming.partialText),
                            nowEpochMs = System.currentTimeMillis(),
                        )
                        streaming.partialText to requireNotNull(pending.messageId)
                    } finally {
                        finish.countDown()
                    }
                    generation.await()
                    val success = vm.uiState.value as UiState.Success
                    val body = request.await()
                    assertTrue(body.getBoolean("stream"))
                    val messages = body.getJSONArray("messages")
                    assertEquals(prompt, messages.getJSONObject(messages.length() - 1).getString("content"))
                    assertEquals(expectedFinal, success.outputText)
                    assertEquals(expectedPartial, partialText)
                    assertEquals(rawReply.takeUnless { it == expectedFinal }, success.originalResponse)

                    val finalText = buildFinalizedStreamingResponseForPersist(
                        success.outputText,
                        mode,
                        preserveMarkdown = success.preserveMarkdown,
                    )
                    val saved = coordinator.complete(pendingId, createAssistantMessage(chatId, finalText))
                    assertEquals(pendingId, saved.messageId)
                    assertEquals(expectedFinal, repository.readHistoryBody(pendingId))
                }
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun `Ollama completes and stores the full reply without logging the body`() = runTest(dispatcher) {
        val marker = "REMOTE_REPLY_FIXTURE"
        val reply = "$marker 日本語🍀\n" + "あ".repeat(9_000) + " $marker"
        LocalStreamingChatServer(nativeChat = { _, output ->
            output.appendLine(JSONObject().put("response", reply).put("done", true).toString())
        }).use { server ->
            val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ChatDatabase::class.java)
                .allowMainThreadQueries().build()
            try {
                val repository = ChatRepository(database.messageDao(), database.chatDao())
                val chatId = repository.newChat(Chat(title = "Reply privacy fixture"))
                withReplyLoggingModel(server.url, RemoteProvider.OLLAMA, repository) { vm ->
                    ShadowLog.clear()
                    val prompt = "質問の全文"
                    vm.insertMessage(Message(chatId = chatId, message = prompt, isSendbyMe = true))
                    vm.sendPrompt(prompt, "fixture-model", chatId = chatId, includeHistory = false)
                    val success = vm.uiState.value as UiState.Success
                    assertEquals(reply, success.outputText)
                    val coordinator = AssistantMessageLifecycleCoordinator(OllamaViewModelAssistantMessageLifecycleStore(vm))
                    val finalText = buildFinalizedStreamingResponseForPersist(
                        success.outputText,
                        preserveMarkdown = success.preserveMarkdown,
                    )
                    val saved = coordinator.complete(null, createAssistantMessage(chatId, finalText))
                    assertEquals(reply, repository.readHistoryBody(requireNotNull(saved.messageId)))
                    assertEquals(prompt, repository.getMessagesSnapshot(chatId).first().message)
                    assertNoReplyInLogs(marker)
                }
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun `a new Lemonade inference waits for an already admitted immediate unload`() = runTest(dispatcher) {
        val loaded = AtomicBoolean(true)
        val chatCount = AtomicInteger(0)
        val unloading = CountDownLatch(1)
        val finishUnload = CountDownLatch(1)
        val secondChat = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousMode = settings.lemonadeAutoUnloadModeFlow.first()
        try {
            settings.saveLemonadeAutoUnloadMode(LemonadeAutoUnloadMode.AFTER_RESPONSE)
            LocalStreamingChatServer(management = { line, _, body ->
                when {
                    line.startsWith("GET /v1/health ") -> {
                        val rows = org.json.JSONArray()
                        if (loaded.get()) rows.put(JSONObject().put("model_name", "fixture-model").put("last_use", 10L))
                        200 to JSONObject().put("all_models_loaded", rows)
                    }
                    line.startsWith("POST /v1/unload ") -> {
                        assertEquals("fixture-model", JSONObject(body).getString("model_name"))
                        unloading.countDown()
                        check(finishUnload.await(10, TimeUnit.SECONDS))
                        loaded.set(false)
                        events += "unload-finished"
                        200 to JSONObject()
                    }
                    else -> 200 to JSONObject()
                }
            }) { _, out ->
                val chat = chatCount.incrementAndGet()
                loaded.set(true)
                events += "chat-$chat"
                if (chat == 2) secondChat.countDown()
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"回答\"}}]}\n\n")
                out.write("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
                out.flush()
            }.use { server ->
                withReplyLoggingModel("${server.url}/v1", RemoteProvider.LEMONADE,
                    ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                    try {
                        vm.sendPrompt("first", "fixture-model", includeHistory = false)
                        assertTrue(withContext(Dispatchers.IO) { unloading.await(5, TimeUnit.SECONDS) })
                        val ready = CompletableDeferred<Unit>()
                        val next = async {
                            vm.sendPrompt("second", "fixture-model", includeHistory = false,
                                onInferenceStarting = { ready.complete(Unit) })
                        }
                        withContext(Dispatchers.IO) { withTimeout(5_000) { ready.await() } }
                        assertFalse(withContext(Dispatchers.IO) { secondChat.await(200, TimeUnit.MILLISECONDS) })
                        finishUnload.countDown()
                        next.await()
                        assertTrue(events.indexOf("unload-finished") in 0 until events.indexOf("chat-2"))
                    } finally {
                        finishUnload.countDown()
                    }
                }
            }
        } finally {
            settings.saveLemonadeAutoUnloadMode(previousMode)
        }
    }

    @Test
    fun `clearing an old Lemonade reservation preserves the replacement with another mode`() = runTest(dispatcher) {
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previous = settings.getPendingLemonadeAutoUnloadOrNull()
        val old = PendingLemonadeAutoUnload("http://localhost:13305", "fixture-model",
            LemonadeAutoUnloadMode.AFTER_5_MIN, 12345L, 10L)
        val replacement = old.copy(mode = LemonadeAutoUnloadMode.AFTER_15_MIN)
        try {
            settings.savePendingLemonadeAutoUnload(old)
            settings.savePendingLemonadeAutoUnload(replacement)
            settings.clearPendingLemonadeAutoUnload(old)
            assertEquals(replacement, settings.getPendingLemonadeAutoUnloadOrNull())
        } finally {
            settings.getPendingLemonadeAutoUnloadOrNull()?.let { settings.clearPendingLemonadeAutoUnload(it) }
            previous?.let { settings.savePendingLemonadeAutoUnload(it) }
        }
    }

    @Test
    fun `a restored Lemonade reservation deleted during its health check cannot unload`() = runTest(dispatcher) {
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousMode = settings.lemonadeAutoUnloadModeFlow.first()
        val previous = settings.getPendingLemonadeAutoUnloadOrNull()
        val healthStarted = CountDownLatch(1)
        val finishHealth = CountDownLatch(1)
        val unloadPosted = CountDownLatch(1)
        try {
            settings.saveLemonadeAutoUnloadMode(LemonadeAutoUnloadMode.AFTER_5_MIN)
            LocalStreamingChatServer(management = { line, _, _ ->
                when {
                    line.startsWith("GET /v1/health ") -> {
                        healthStarted.countDown()
                        check(finishHealth.await(10, TimeUnit.SECONDS))
                        200 to JSONObject().put("all_models_loaded", org.json.JSONArray().put(
                            JSONObject().put("model_name", "fixture-model").put("last_use", 10L)))
                    }
                    line.startsWith("POST /v1/unload ") -> {
                        unloadPosted.countDown()
                        200 to JSONObject()
                    }
                    else -> 200 to JSONObject()
                }
            }).use { server ->
                val url = "${server.url}/v1"
                val pending = PendingLemonadeAutoUnload(url, "fixture-model", LemonadeAutoUnloadMode.AFTER_5_MIN,
                    System.currentTimeMillis() - 1000L, 10L)
                settings.savePendingLemonadeAutoUnload(pending)
                withReplyLoggingModel(url, RemoteProvider.LEMONADE, ChatRepository(FakeMessageDao(), FakeChatDao())) {
                    try {
                        assertTrue("The saved reservation must be restored", withContext(Dispatchers.IO) {
                            healthStarted.await(5, TimeUnit.SECONDS)
                        })
                        settings.clearPendingLemonadeAutoUnload(pending)
                        finishHealth.countDown()
                        assertFalse("A deleted reservation sent an unload request", withContext(Dispatchers.IO) {
                            unloadPosted.await(1, TimeUnit.SECONDS)
                        })
                    } finally {
                        finishHealth.countDown()
                    }
                }
            }
        } finally {
            settings.getPendingLemonadeAutoUnloadOrNull()?.let { settings.clearPendingLemonadeAutoUnload(it) }
            previous?.let { settings.savePendingLemonadeAutoUnload(it) }
            settings.saveLemonadeAutoUnloadMode(previousMode)
        }
    }

    @Test
    fun `NDJSON and SSE error payloads are excluded from logs and chat errors`() = runTest(dispatcher) {
        val marker = "PRIVATE_REMOTE_PAYLOAD_FIXTURE"
        assertRemoteResponseError(
            LocalStreamingChatServer(nativeChat = { _, out -> out.appendLine("invalid NDJSON $marker") }),
            RemoteProvider.OLLAMA, marker, "reason=INVALID_JSON",
        )
        val error = JSONObject().put("error", JSONObject().put("message", marker))
        assertRemoteResponseError(
            LocalStreamingChatServer { _, out -> out.appendLine("data: $error") },
            RemoteProvider.OPENAI_COMPATIBLE, marker, "reason=SERVER_ERROR",
        )
        assertRemoteResponseError(
            LocalStreamingChatServer { _, out -> out.appendLine("data: invalid SSE $marker") },
            RemoteProvider.OPENAI_COMPATIBLE, marker, "reason=INVALID_JSON",
        )
        assertRemoteResponseError(
            LocalStreamingChatServer(management = { _, _, _ -> 503 to error }),
            RemoteProvider.OLLAMA, marker, "reason=HTTP_ERROR httpStatus=503",
        )
        assertRemoteResponseError(
            LocalStreamingChatServer(chatStatus = 503) { _, out -> out.write(error.toString()) },
            RemoteProvider.OPENAI_COMPATIBLE, marker, "reason=HTTP_ERROR httpStatus=503",
        )
    }

    @Test
    fun `SSE chat keeps reasoning out of the answer and consumes content and usage on finish`() = runTest(dispatcher) {
        LocalStreamingChatServer { _, out ->
            out.write(
                """
                : keepalive

                data: {"model":"sse-model","choices":[{"delta":{"reasoning_content":"fixture reasoning"}}]}

                data: {"choices":[{"delta":{"content":"回答"}}]}

                data: {"choices":[{"delta":{"content":"です。"},"finish_reason":"length"}],"usage":{"prompt_tokens":8,"completion_tokens":4}}

                data: {"choices":[{"delta":{"content":"終了後の本文"}}]}
                """.trimIndent() + "\n\n",
            )
        }.use { server ->
            withReplyLoggingModel(server.url, RemoteProvider.OPENAI_COMPATIBLE,
                ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                vm.sendPrompt("fixture question", "fixture-model", includeHistory = false)

                assertEquals("回答です。", (vm.uiState.value as UiState.Success).outputText)
                val stats = requireNotNull(vm.latestInferenceStats.value)
                assertEquals("sse-model", stats.modelName)
                assertEquals("length", stats.finishReason)
                assertEquals(8, stats.inputTokens)
                assertEquals(4, stats.outputTokens)
            }
        }
    }

    @Test
    fun `SSE chat rejects EOF before a finish event`() = runTest(dispatcher) {
        LocalStreamingChatServer { _, out ->
            out.write("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n")
        }.use { server ->
            withReplyLoggingModel(server.url, RemoteProvider.OPENAI_COMPATIBLE,
                ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                vm.sendPrompt("fixture question", "fixture-model", includeHistory = false)

                assertEquals(
                    RemoteResponseException.Reason.INCOMPLETE_STREAM.userMessage,
                    (vm.uiState.value as UiState.Error).errorMessage,
                )
                assertNull(vm.latestInferenceStats.value)
            }
        }
    }

    @Test
    fun `SSE chat cancellation releases a blocked response read`() = runTest(dispatcher) {
        val releaseResponse = CountDownLatch(1)
        LocalStreamingChatServer { _, out ->
            out.write("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n")
            out.flush()
            check(releaseResponse.await(15, TimeUnit.SECONDS))
        }.use { server ->
            withReplyLoggingModel(server.url, RemoteProvider.OPENAI_COMPATIBLE,
                ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                val generation = async { vm.sendPrompt("fixture question", "fixture-model", includeHistory = false) }
                try {
                    val partial = withContext(Dispatchers.IO) {
                        withTimeout(5_000) { vm.uiState.first { it is UiState.Streaming } }
                    }
                    assertEquals("partial", (partial as UiState.Streaming).partialText)
                    vm.cancelRemoteRequest()
                    withContext(Dispatchers.IO) { withTimeout(5_000) { generation.join() } }

                    assertTrue(generation.isCancelled)
                    assertEquals(partial, vm.uiState.value)
                    assertNull(vm.latestInferenceStats.value)
                    assertNull(vm.remoteInferenceProgress.value)
                } finally {
                    releaseResponse.countDown()
                    generation.cancelAndJoin()
                }
            }
        }
    }

    @Test
    fun `Ollama rejects an oversized line while the response is still open`() = runTest(dispatcher) {
        assertOversizedStreamFailure(RemoteProvider.OLLAMA) { output ->
            // No line separator or EOF follows the oversized line.
            output.write("あ".repeat((REMOTE_INFERENCE_MAX_LINE_BYTES / 3L + 1L).toInt()))
        }
    }

    @Test
    fun `OpenAI compatible SSE counts many ignored chunks toward the response limit`() = runTest(dispatcher) {
        assertOversizedStreamFailure(RemoteProvider.OPENAI_COMPATIBLE) { output ->
            val comment = ": " + "x".repeat(64 * 1024)
            repeat((REMOTE_INFERENCE_MAX_RESPONSE_BYTES / (comment.length + 1) + 1L).toInt()) {
                output.appendLine(comment)
            }
        }
    }

    private suspend fun TestScope.assertOversizedStreamFailure(
        provider: RemoteProvider,
        writeOversizedStream: (BufferedWriter) -> Unit,
    ) {
        val partial = "途中の応答。"
        val recovered = "次の正常な応答です。"
        val clientDisconnected = CountDownLatch(1)
        val sendRemainder = CountDownLatch(1)
        val chatCount = AtomicInteger()
        val respond: (JSONObject, BufferedWriter) -> Unit = { _, output ->
            val firstRequest = chatCount.incrementAndGet() == 1
            val text = if (firstRequest) partial else recovered
            if (provider == RemoteProvider.OLLAMA) {
                output.appendLine(JSONObject().put("response", text).put("done", !firstRequest).toString())
            } else {
                val choice = JSONObject().put("delta", JSONObject().put("content", text))
                if (!firstRequest) choice.put("finish_reason", "stop")
                output.appendLine("data: " + JSONObject().put("choices", JSONArray().put(choice)))
            }
            if (firstRequest) {
                output.flush()
                check(sendRemainder.await(15, TimeUnit.SECONDS))
                writeOversizedStream(output)
            }
        }
        LocalStreamingChatServer(nativeChat = respond, onChatClientDisconnected = clientDisconnected::countDown, chat = respond).use { server ->
            val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ChatDatabase::class.java)
                .allowMainThreadQueries().build()
            try {
                val repository = ChatRepository(database.messageDao(), database.chatDao())
                val chatId = repository.newChat(Chat(title = "Response size fixture"))
                withReplyLoggingModel(server.url, provider, repository) { vm ->
                    val lifecycle = AssistantMessageLifecycleCoordinator(OllamaViewModelAssistantMessageLifecycleStore(vm))
                    val chat = async { vm.sendPrompt("question", "fixture-model", chatId = chatId, includeHistory = false) }
                    try {
                        val preview = vm.uiState.first { it is UiState.Streaming || it is UiState.Error }
                        assertEquals(UiState.Streaming(partial), preview)
                        val messageId = lifecycle.upsertPlaceholder(
                            existingMessageId = null,
                            placeholderPayload = createAssistantMessage(chatId, partial).copy(status = MessageStatus.PENDING),
                            nowEpochMs = System.currentTimeMillis(),
                        ).messageId
                        assertEquals(MessageStatus.GENERATING, repository.getMessagesSnapshot(chatId).single().status)

                        sendRemainder.countDown()
                        chat.await()
                        val error = (vm.uiState.value as UiState.Error).errorMessage
                        assertEquals(RemoteResponseException.Reason.RESPONSE_TOO_LARGE.userMessage, error)
                        assertNull(vm.remoteInferenceProgress.value)
                        assertNull(vm.latestInferenceStats.value)
                        assertFalse(vm.hasActiveRemoteRequest())
                        val disconnected = withContext(Dispatchers.IO) { clientDisconnected.await(5, TimeUnit.SECONDS) }
                        assertTrue("The client should close the socket while the body is still open", disconnected)

                        lifecycle.fail(requireNotNull(messageId), createAssistantMessage(chatId, error), System.currentTimeMillis())
                        val saved = repository.getMessagesSnapshot(chatId).single()
                        assertEquals(messageId, saved.messageID)
                        assertEquals(MessageStatus.FAILED, saved.status)
                        assertEquals(error, repository.readHistoryBody(saved.messageID))

                        vm.sendPrompt("next question", "fixture-model", chatId = chatId, includeHistory = false)
                        assertEquals(recovered, (vm.uiState.value as UiState.Success).outputText)
                    } finally {
                        sendRemainder.countDown()
                    }
                }
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun `Ollama retries failed model details and reuses the next successful context window`() = runTest(dispatcher) {
        val showRequests = AtomicInteger()
        val outputBudgets = CopyOnWriteArrayList<Int>()
        val prompt = "question"
        val window = 2048
        LocalStreamingChatServer(nativeChat = { request, out ->
            outputBudgets += request.getJSONObject("options").getInt("num_predict")
            out.appendLine("""{"response":"回答","done":true,"prompt_eval_count":32,"eval_count":8}""")
        }, management = { line, _, body ->
            check(line.startsWith("POST /api/show "))
            check(JSONObject(body).getString("model") == "fixture-model")
            when (showRequests.incrementAndGet()) {
                1 -> 503 to JSONObject()
                2 -> 200 to JSONObject().put("error", "temporarily unavailable")
                else -> 200 to JSONObject().put("context_window", window)
            }
        }).use { server ->
            withReplyLoggingModel(server.url, RemoteProvider.OLLAMA,
                ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                repeat(2) { attempt ->
                    vm.sendPrompt(prompt, "fixture-model", includeHistory = false)
                    assertTrue(vm.uiState.value is UiState.Success)
                    assertEquals(attempt + 1, showRequests.get())
                    val stats = requireNotNull(vm.latestInferenceStats.value)
                    assertEquals(ContextWindowFetchState.UNAVAILABLE, stats.contextWindowFetchState)
                    assertNull(stats.contextWindow)
                }
                repeat(2) {
                    vm.sendPrompt(prompt, "fixture-model", includeHistory = false)
                    assertTrue(vm.uiState.value is UiState.Success)
                    assertEquals(3, showRequests.get())
                    val stats = requireNotNull(vm.latestInferenceStats.value)
                    assertEquals(ContextWindowFetchState.AVAILABLE, stats.contextWindowFetchState)
                    assertEquals(window, stats.contextWindow)
                    assertEquals(40.0 / window, requireNotNull(stats.contextUsageRatio), 0.0)
                }
                val promptWithPolicy = NaturalConversationPolicy.REMOTE_INSTRUCTIONS + "\n\n" + prompt
                val fallbackBudget = resolveRemoteChatTokenBudget(null, promptWithPolicy).effectiveOutputTokens
                val resolvedBudget = resolveRemoteChatTokenBudget(window, promptWithPolicy).effectiveOutputTokens
                assertEquals(listOf(fallbackBudget, fallbackBudget, resolvedBudget, resolvedBudget), outputBudgets.toList())
            }
        }
    }

    @Test
    fun `successful Ollama model details without a context window keep the model capabilities cached`() = runTest(dispatcher) {
        val showRequests = AtomicInteger()
        LocalStreamingChatServer(nativeChat = { _, out ->
            out.appendLine("""{"response":"回答","done":true}""")
        }, management = { line, _, _ ->
            if (line.startsWith("GET /api/tags ")) {
                200 to JSONObject("""{"models":[{"name":"fixture-model"}]}""")
            } else {
                check(line.startsWith("POST /api/show "))
                showRequests.incrementAndGet()
                200 to JSONObject("""{"capabilities":["completion","vision"]}""")
            }
        }).use { server ->
            withReplyLoggingModel(server.url, RemoteProvider.OLLAMA,
                ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                vm.loadAvailableModels()
                withContext(Dispatchers.IO) {
                    withTimeout(5_000) { vm.availableModels.first { it.singleOrNull()?.capabilities?.image == true } }
                }
                repeat(2) {
                    vm.sendPrompt("question", "fixture-model", includeHistory = false)
                    assertTrue(vm.uiState.value is UiState.Success)
                    assertEquals(1, showRequests.get())
                    val stats = requireNotNull(vm.latestInferenceStats.value)
                    assertEquals(ContextWindowFetchState.UNAVAILABLE, stats.contextWindowFetchState)
                    assertNull(stats.contextWindow)
                    assertEquals(true, vm.availableModels.value.single().capabilities.image)
                }
            }
        }
    }

    @Test
    fun `Ollama send waits for the same model details already being prefetched`() = runTest(dispatcher) {
        val showRequests = AtomicInteger()
        val firstShow = CountDownLatch(1)
        val secondShow = CountDownLatch(1)
        val finishShow = CountDownLatch(1)
        val outputBudgets = CopyOnWriteArrayList<Int>()
        LocalStreamingChatServer(nativeChat = { request, out ->
            outputBudgets += request.getJSONObject("options").getInt("num_predict")
            out.appendLine("""{"response":"回答","done":true}""")
        }, management = { line, _, _ ->
            check(line.startsWith("POST /api/show "))
            if (showRequests.incrementAndGet() == 1) firstShow.countDown() else secondShow.countDown()
            check(finishShow.await(10, TimeUnit.SECONDS))
            200 to JSONObject().put("context_window", 2048)
        }).use { server ->
            withReplyLoggingModel(server.url, RemoteProvider.OLLAMA,
                ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                try {
                    vm.updateSelectedModel("fixture-model")
                    assertTrue(withContext(Dispatchers.IO) { firstShow.await(5, TimeUnit.SECONDS) })
                    val inference = async { vm.sendPrompt("question", "fixture-model", includeHistory = false) }
                    runCurrent()
                    assertFalse(withContext(Dispatchers.IO) { secondShow.await(250, TimeUnit.MILLISECONDS) })
                    assertEquals(UiState.Loading, vm.uiState.value)
                    assertFalse(inference.isCompleted)
                    assertTrue(outputBudgets.isEmpty())
                    finishShow.countDown()
                    inference.await()
                    assertTrue(vm.uiState.value is UiState.Success)
                    assertEquals(1, showRequests.get())
                    assertEquals(2048, vm.latestInferenceStats.value?.contextWindow)
                    assertEquals(ContextWindowFetchState.AVAILABLE, vm.latestInferenceStats.value?.contextWindowFetchState)
                    assertEquals(listOf(resolveRemoteChatTokenBudget(2048, NaturalConversationPolicy.REMOTE_INSTRUCTIONS + "\n\nquestion").effectiveOutputTokens), outputBudgets.toList())
                } finally {
                    finishShow.countDown()
                }
            }
        }
    }

    @Test
    fun `cancelling an Ollama send leaves its pending model details available to the next send`() = runTest(dispatcher) {
        val showRequests = AtomicInteger()
        val firstShow = CountDownLatch(1)
        val secondShow = CountDownLatch(1)
        val finishShow = CountDownLatch(1)
        val chatRequests = AtomicInteger()
        LocalStreamingChatServer(nativeChat = { _, out ->
            chatRequests.incrementAndGet()
            out.appendLine("""{"response":"回答","done":true}""")
        }, management = { line, _, _ ->
            check(line.startsWith("POST /api/show "))
            if (showRequests.incrementAndGet() == 1) firstShow.countDown() else secondShow.countDown()
            check(finishShow.await(10, TimeUnit.SECONDS))
            200 to JSONObject().put("context_window", 2048)
        }).use { server ->
            withReplyLoggingModel(server.url, RemoteProvider.OLLAMA,
                ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                try {
                    val cancelled = async { vm.sendPrompt("cancelled", "fixture-model", includeHistory = false) }
                    assertTrue(withContext(Dispatchers.IO) { firstShow.await(5, TimeUnit.SECONDS) })
                    vm.cancelRemoteRequest()
                    withContext(Dispatchers.IO) { withTimeout(5_000) { cancelled.join() } }
                    assertTrue(cancelled.isCancelled)
                    assertEquals(0, chatRequests.get())
                    assertNull(vm.latestInferenceStats.value)

                    vm.updateSelectedModel("fixture-model")
                    val next = async { vm.sendPrompt("next", "fixture-model", includeHistory = false) }
                    runCurrent()
                    assertFalse(withContext(Dispatchers.IO) { secondShow.await(250, TimeUnit.MILLISECONDS) })
                    assertEquals(0, chatRequests.get())
                    finishShow.countDown()
                    next.await()
                    assertTrue(vm.uiState.value is UiState.Success)
                    assertEquals(1, showRequests.get())
                    assertEquals(1, chatRequests.get())
                    assertEquals(2048, vm.latestInferenceStats.value?.contextWindow)
                    assertEquals(ContextWindowFetchState.AVAILABLE, vm.latestInferenceStats.value?.contextWindowFetchState)
                } finally {
                    finishShow.countDown()
                }
            }
        }
    }

    @Test
    fun `cancelling an Ollama call lets the next send complete while the first server response is blocked`() = runTest(dispatcher) {
        verifyCancelledCallReleasesTransport(RemoteProvider.OLLAMA)
    }

    @Test
    fun `cancelling an OpenAI compatible call lets the next send complete while the first server response is blocked`() = runTest(dispatcher) {
        verifyCancelledCallReleasesTransport(RemoteProvider.OPENAI_COMPATIBLE)
    }

    private suspend fun TestScope.verifyCancelledCallReleasesTransport(provider: RemoteProvider) {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val chatRequests = AtomicInteger()
        val chat: (JSONObject, BufferedWriter) -> Unit = { _, out ->
            if (chatRequests.incrementAndGet() == 1) {
                out.flush()
                firstStarted.countDown()
                check(releaseFirst.await(15, TimeUnit.SECONDS))
            } else if (provider == RemoteProvider.OLLAMA) {
                out.appendLine("""{"response":"次の応答","done":true}""")
            } else {
                out.appendLine("""data: {"choices":[{"delta":{"content":"次の応答"}}]}""").appendLine()
                out.appendLine("""data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""").appendLine()
            }
        }
        LocalStreamingChatServer(nativeChat = chat, chat = chat).use { server ->
            withReplyLoggingModel(server.url, provider, ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                try {
                    val first = async { vm.sendPrompt("first", "fixture-model", includeHistory = false) }
                    assertTrue(withContext(Dispatchers.IO) { firstStarted.await(5, TimeUnit.SECONDS) })

                    vm.cancelRemoteRequest()
                    val next = async { vm.sendPrompt("next", "fixture-model", includeHistory = false) }
                    withContext(Dispatchers.IO) {
                        withTimeout(5_000) {
                            next.await()
                            first.join()
                        }
                    }
                    assertTrue(first.isCancelled)
                    assertEquals(2, chatRequests.get())
                    assertEquals("次の応答", (vm.uiState.value as UiState.Success).outputText)
                    assertNull(vm.remoteInferenceProgress.value)
                } finally {
                    releaseFirst.countDown()
                }
            }
        }
    }

    @Test
    fun `failed Lemonade background model details can be retried after the reply completes`() = runTest(dispatcher) {
        val showRequests = AtomicInteger()
        val finishFirstShow = CountDownLatch(1)
        LocalStreamingChatServer(management = { line, _, _ ->
            check(line.startsWith("POST /api/show "))
            if (showRequests.incrementAndGet() == 1) {
                check(finishFirstShow.await(10, TimeUnit.SECONDS))
                503 to JSONObject()
            } else {
                200 to JSONObject().put("context_window", 2048)
            }
        }) { _, out ->
            out.write("data: {\"choices\":[{\"delta\":{\"content\":\"回答\"}}]}\n\n")
            out.write("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
            out.flush()
        }.use { server ->
            withReplyLoggingModel(server.url, RemoteProvider.LEMONADE,
                ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                try {
                    vm.sendPrompt("first", "fixture-model", includeHistory = false)
                    assertEquals("回答", (vm.uiState.value as? UiState.Success)?.outputText)
                    assertEquals(ContextWindowFetchState.LOADING, vm.latestInferenceStats.value?.contextWindowFetchState)
                    finishFirstShow.countDown()
                    withContext(Dispatchers.IO) {
                        withTimeout(5_000) {
                            vm.latestInferenceStats.first { it?.contextWindowFetchState == ContextWindowFetchState.UNAVAILABLE }
                        }
                    }
                    assertEquals(1, showRequests.get())

                    vm.sendPrompt("second", "fixture-model", includeHistory = false)
                    assertEquals("回答", (vm.uiState.value as? UiState.Success)?.outputText)
                    val stats = withContext(Dispatchers.IO) {
                        withTimeout(5_000) {
                            vm.latestInferenceStats.first { it?.contextWindowFetchState == ContextWindowFetchState.AVAILABLE }
                        }
                    }
                    assertEquals(2048, stats?.contextWindow)
                    assertEquals(2, showRequests.get())
                } finally {
                    finishFirstShow.countDown()
                }
            }
        }
    }

    private suspend fun assertRemoteResponseError(
        server: LocalStreamingChatServer,
        provider: RemoteProvider,
        marker: String,
        logDetails: String,
    ) {
        server.use {
            withReplyLoggingModel(server.url, provider, ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                ShadowLog.clear()
                vm.sendPrompt("fixture question", "fixture-model", includeHistory = false)
                val error = (vm.uiState.value as UiState.Error).errorMessage
                assertFalse(marker in error)
                if (logDetails.endsWith("503")) assertTrue("HTTP 503" in error)
                val log = ShadowLog.getLogsForTag("OllamaError").last()
                assertTrue(log.msg, logDetails in log.msg)
                assertNull(log.throwable)
                assertNoReplyInLogs(marker)
            }
        }
    }

    private fun assertNoReplyInLogs(marker: String) {
        assertFalse(ShadowLog.getLogs().any { marker in it.msg.orEmpty() || marker in it.throwable?.toString().orEmpty() })
    }

    private suspend fun withReplyLoggingModel(
        url: String,
        provider: RemoteProvider,
        repository: ChatRepository,
        markdownMode: MarkdownStreamingMode = MarkdownStreamingMode.DEFAULT,
        check: suspend (OllamaViewModel) -> Unit,
    ) {

        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousCodexEnabled = settings.codexExecutionSettingsFlow.first().enabled
        val previousMarkdownMode = settings.markdownStreamingModeFlow.first()
        val previousUrl = RetrofitClient.currentBaseUrl()
        var vm: OllamaViewModel? = null
        try {
            settings.saveRemoteProvider(provider)
            settings.saveCodexEnabled(false)
            settings.saveMarkdownStreamingMode(markdownMode)
            RetrofitClient.initialize(selectedServer(url))
            val model = OllamaViewModel(repository, ModelPreferenceRepository(FakeModelPreferenceDao()), settings,
                "fixture-model", MutableStateFlow(url), shouldAutoLoadModels = false)
            vm = model
            check(model)
        } finally {
            closeModel(vm)
            settings.saveRemoteProvider(previousProvider)
            settings.saveCodexEnabled(previousCodexEnabled)
            settings.saveMarkdownStreamingMode(previousMarkdownMode)
            RetrofitClient.initialize(selectedServer(previousUrl))
        }
    }

    private fun selectedServer(address: String) = BaseUrlProvider {
        listOfNotNull(address.takeIf(String::isNotBlank)?.let { BaseUrl(url = it, isActive = true) })
    }

    @Test
    fun `a failed LM Studio probe cannot send an audio attachment without local transcription`() = runTest(dispatcher) {
        val chatRequests = CopyOnWriteArrayList<JSONObject>()
        LocalStreamingChatServer(management = { _, _, _ -> 503 to JSONObject() }) { request, _ ->
            chatRequests += request
        }.use { server ->
            val context = RuntimeEnvironment.getApplication()
            val audioUri = Uri.parse("file:///remote-audio-route.wav")
            ShadowMediaExtractor.addTrack(
                DataSource.toDataSource(context, audioUri, null),
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, 16_000, 1),
                ByteArray(320),
            )
            withReplyLoggingModel(server.url, RemoteProvider.OPENAI_COMPATIBLE, ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                withContext(Dispatchers.IO) {
                    vm.sendPrompt("fixture question", "fixture-model", context = context, audioUri = audioUri, includeHistory = false)
                }

                val error = vm.uiState.value as UiState.Error
                assertEquals("音声を送るには、設定で音声入力に対応する LiteRT-LM モデルを登録してください。", error.errorMessage)
                assertTrue(chatRequests.isEmpty())
            }
        }
    }

    @Test
    fun `a legacy connection key requires HTTPS before preparing attachments`() = runTest(dispatcher) {
        val endpoint = "http://pc.local:8765/v1"
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousConnection = settings.openAiConnectionSettingsFlow.first()
        val previousCodex = settings.codexExecutionSettingsFlow.first()
        val previousUrl = RetrofitClient.currentBaseUrl()
        val vm = OllamaViewModel(
            ChatRepository(FakeMessageDao(), FakeChatDao()),
            ModelPreferenceRepository(FakeModelPreferenceDao()),
            settings, "fixture-model", MutableStateFlow(endpoint), shouldAutoLoadModels = false,
        )
        try {
            settings.saveRemoteProvider(RemoteProvider.OPENAI_COMPATIBLE)
            settings.saveOpenAiConnectionSettings(StrataConnectionSettings(endpoint, "fixture-key"))
            settings.saveCodexEnabled(false)
            RetrofitClient.initialize(selectedServer(endpoint))
            var prepared = false
            vm.sendPrompt(
                prompt = "Synthetic draft",
                model = "fixture-model",
                attachmentUris = listOf(Uri.parse("content://fixture/image")),
                onRequestPrepared = { prepared = true },
            )
            assertEquals(UiState.Error(AUTHENTICATED_HTTPS_REQUIRED), vm.uiState.value)
            assertFalse(prepared)
        } finally {
            closeModel(vm)
            settings.saveRemoteProvider(previousProvider)
            settings.saveOpenAiConnectionSettings(previousConnection)
            settings.saveCodexEnabled(previousCodex.enabled)
            RetrofitClient.initialize(selectedServer(previousUrl))
        }
    }

    @Test
    fun `invalid selected server blocks text and attachments before contacting a saved alternative`() = runTest(dispatcher) {
        val requests = CopyOnWriteArrayList<String>()
        val record: (JSONObject, java.io.BufferedWriter) -> Unit = { _, _ -> requests += "chat" }
        val candidate = LocalStreamingChatServer(nativeChat = record, chat = record, management = { _, _, _ ->
            requests += "management"
            200 to JSONObject()
        })
        val previousUrl = RetrofitClient.currentBaseUrl()
        val vm = OllamaViewModel(
            ChatRepository(FakeMessageDao(), FakeChatDao()),
            ModelPreferenceRepository(FakeModelPreferenceDao()),
            SettingsPreferences(RuntimeEnvironment.getApplication()),
            "fixture-model",
            MutableStateFlow(candidate.url),
            shouldAutoLoadModels = false,
        )
        try {
            RetrofitClient.initialize({
                listOf(BaseUrl(1, "invalid URL", true), BaseUrl(2, candidate.url))
            })
            var prepared = false
            vm.sendPrompt(
                prompt = "Synthetic draft",
                model = "fixture-model",
                attachmentUris = listOf(Uri.parse("content://fixture/synthetic-image")),
                onRequestPrepared = { prepared = true },
            )
            assertEquals(UiState.Error(SERVER_SELECTION_REQUIRED_MESSAGE), vm.uiState.value)
            assertFalse(prepared)
            assertTrue(requests.isEmpty())
        } finally {
            closeModel(vm)
            candidate.close()
            RetrofitClient.initialize(selectedServer(previousUrl))
        }
    }

    @Test
    fun `changing the selection after preparation starts keeps the request on its approved server`() = runTest(dispatcher) {
        val requests = CopyOnWriteArrayList<JSONObject>()
        val otherRequests = CopyOnWriteArrayList<JSONObject>()
        val original = LocalStreamingChatServer(nativeChat = { request, output ->
            requests += request
            output.write("{\"message\":{\"role\":\"assistant\",\"content\":\"Fixture reply\"},\"done\":true}\n")
            output.flush()
        })
        val other = LocalStreamingChatServer(nativeChat = { request, _ -> otherRequests += request })
        val previousUrl = RetrofitClient.currentBaseUrl()
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousCodex = settings.codexExecutionSettingsFlow.first()
        val selectedUrl = MutableStateFlow(original.url)
        val vm = OllamaViewModel(
            ChatRepository(FakeMessageDao(), FakeChatDao()),
            ModelPreferenceRepository(FakeModelPreferenceDao()),
            settings, "fixture-model", selectedUrl, shouldAutoLoadModels = false,
        )
        try {
            settings.saveRemoteProvider(RemoteProvider.OLLAMA)
            settings.saveCodexEnabled(false)
            RetrofitClient.initialize(selectedServer(original.url))
            vm.sendPrompt(
                prompt = "Synthetic draft",
                model = "fixture-model",
                onRequestPrepared = {
                    RetrofitClient.refreshBaseUrl(selectedServer(other.url))
                    selectedUrl.value = other.url
                },
            )
            assertEquals("Fixture reply", (vm.uiState.value as? UiState.Success)?.outputText)
            val sentMessages = requests.single().getJSONArray("messages")
            assertEquals(2, sentMessages.length())
            assertEquals("system", sentMessages.getJSONObject(0).getString("role"))
            assertEquals(NaturalConversationPolicy.REMOTE_INSTRUCTIONS, sentMessages.getJSONObject(0).getString("content"))
            assertEquals("user", sentMessages.getJSONObject(1).getString("role"))
            assertEquals("Synthetic draft", sentMessages.getJSONObject(1).getString("content"))
            assertTrue(otherRequests.isEmpty())

            vm.sendPrompt("Stale composer draft", "fixture-model", expectedBaseUrl = original.url)
            assertEquals(UiState.Error(SERVER_SELECTION_REQUIRED_MESSAGE), vm.uiState.value)
            assertTrue(otherRequests.isEmpty())
        } finally {
            closeModel(vm)
            original.close()
            other.close()
            settings.saveRemoteProvider(previousProvider)
            settings.saveCodexEnabled(previousCodex.enabled)
            RetrofitClient.initialize(selectedServer(previousUrl))
        }
    }

    @Test fun `live audio discusses specifications on the selected server even with Codex enabled`() = runTest(dispatcher) {
        val requests = CopyOnWriteArrayList<JSONObject>()
        val codexRequests = CopyOnWriteArrayList<JSONObject>()
        val server = LocalStreamingChatServer { request, output ->
            requests += request
            output.write("data: {\"choices\":[{\"delta\":{\"content\":\"どの画面に表示しますか？\"}}]}\n\n")
            output.write("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"); output.flush()
        }
        val bridge = LocalStreamingChatServer { request, output ->
            codexRequests += request
            output.write("data: {\"choices\":[{\"delta\":{\"content\":\"依頼を受け付けました。\"}}]}\n\n")
            output.write("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"); output.flush()
        }
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val beforeProvider = settings.remoteProviderFlow.first()
        val beforeCodex = settings.codexExecutionSettingsFlow.first()
        val beforeTarget = settings.inferenceTargetFlow.first()
        val beforeUrl = RetrofitClient.currentBaseUrl()
        val modelName = "voice-model"
        var model: OllamaViewModel? = null
        try {
            settings.saveInferenceTarget(InferenceTarget.SERVER)
            settings.saveRemoteProvider(RemoteProvider.OPENAI_COMPATIBLE)
            settings.saveCodexConnectionSettings(StrataConnectionSettings(bridge.url, "bridge-fixture"))
            settings.saveCodexEnabled(true)
            RetrofitClient.initialize(selectedServer(server.url))
            val old = Message(chatId = 1, message = "以前の画像を説明して", isSendbyMe = true,
                attachmentUriString = "file:///old-camera-image.jpg")
            val vm = OllamaViewModel(
                ChatRepository(FakeMessageDao(listOf(old)), FakeChatDao()),
                ModelPreferenceRepository(FakeModelPreferenceDao()),
                settings,
                modelName,
                MutableStateFlow(server.url),
                availableModelsFetcher = { _, provider ->
                    if (provider == RemoteProvider.OPENAI_COMPATIBLE) listOf(ModelInfo(modelName)) else emptyList()
                },
            )
            model = vm
            withContext(Dispatchers.Default) {
                withTimeout(5_000) {
                    vm.availableModels.first { models -> models.any { it.name == modelName } }
                    vm.isLoadingModels.first { !it }
                }
            }
            vm.sendPrompt(liveAudioOnlyPrompt("設定に検索欄を追加して"), modelName,
                chatId = 1, codexThreadSuffix = ":live:1:2", includeHistory = false,
                systemInstructions = LIVE_CONVERSATION_INSTRUCTIONS, isLiveConversation = true)
            assertEquals("どの画面に表示しますか？", (vm.uiState.value as? UiState.Success)?.outputText)
            val request = requests.single()
            assertFalse(request.has("lami_codex"))
            assertTrue(codexRequests.isEmpty())
            val messages = request.getJSONArray("messages")
            assertEquals(2, messages.length())
            assertEquals("system", messages.getJSONObject(0).getString("role"))
            assertEquals("$LIVE_CONVERSATION_INSTRUCTIONS\n\n$LIVE_SPECIFICATION_INSTRUCTIONS",
                messages.getJSONObject(0).getString("content"))
            assertEquals("user", messages.getJSONObject(1).getString("role"))
            assertFalse(messages.toString().contains("以前の画像")); assertFalse(messages.toString().contains("old-camera-image"))
            assertTrue(messages.getJSONObject(1).toString().contains("画像は添付されていません"))

            vm.sendPrompt("設定画面の上部に検索欄を実装してください。", modelName, attachmentUris = emptyList(), chatId = 1)
            assertEquals("依頼を受け付けました。", (vm.uiState.value as? UiState.Success)?.outputText)
            assertEquals(1, requests.size)
            assertEquals("openai_compatible", codexRequests.single().getJSONObject("lami_codex").getString("provider"))
            assertTrue(settings.codexExecutionSettingsFlow.first().enabled)
        } finally {
            closeModel(model); server.close(); bridge.close(); settings.saveRemoteProvider(beforeProvider)
            settings.saveCodexConnectionSettings(beforeCodex.connection); settings.saveCodexEnabled(beforeCodex.enabled)
            settings.saveInferenceTarget(beforeTarget)
            RetrofitClient.initialize(selectedServer(beforeUrl))
        }
    }

    @Test
    fun `PC Codex keeps exact HTML source across whitespace and escape deltas`() = runTest(dispatcher) {
        val chunks = listOf("```html", "\n", "<!doctype html>\n<html><style>nav{grid-template-columns:1fr", " ", "90px", " ", "1fr}</style>", "\n", "<script>const lines = text.split('\\n');</script>\n</html>", "\n", "```")
        val requests = CopyOnWriteArrayList<JSONObject>()
        val server = LocalStreamingChatServer { request, output ->
            requests += request
            for (chunk in chunks) {
                val event = JSONObject().put("choices", org.json.JSONArray().put(JSONObject()
                    .put("delta", JSONObject().put("content", chunk))))
                output.write("data: $event\n\n")
            }
            output.write("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
            output.flush()
        }
        val previousUrl = RetrofitClient.currentBaseUrl()
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousCodex = settings.codexExecutionSettingsFlow.first()
        settings.saveRemoteProvider(RemoteProvider.STRATA)
        val context = RuntimeEnvironment.getApplication()
        val database = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val androidId = "a1b2c3d4e5f60718"
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, androidId)
        var vm: OllamaViewModel? = null
        try {
            settings.saveCodexConnectionSettings(StrataConnectionSettings(server.url, "fixture-codex"))
            settings.saveCodexEnabled(true)
            RetrofitClient.initialize(selectedServer(server.url))
            val repository = ChatRepository(database)
            val chatId = repository.newChat(Chat(title = "Codex HTML"))
            val model = OllamaViewModel(repository,
                ModelPreferenceRepository(FakeModelPreferenceDao()), settings, "selected-qwen-model", MutableStateFlow(server.url), false)
            vm = model
            advanceUntilIdle()
            model.sendPrompt("HTMLを書いて", "selected-qwen-model", attachmentUris = emptyList(), context = context, chatId = chatId)
            assertEquals(chunks.joinToString(""), (model.uiState.value as UiState.Success).outputText)
            val persisted = requireNotNull(database.codexConversationDao().find(chatId))
            assertEquals("lami-chat-v2:${persisted.token}", requests.single().getString("user"))
            assertFalse(requests.single().toString().contains(androidId))
            assertEquals("selected-qwen-model", requests.single().getString("model"))
            assertEquals("strata", requests.single().getJSONObject("lami_codex").getString("provider"))
            assertFalse(requests.single().has("tools"))
            val selectedBeforeToggle = model.selectedModel.value
            settings.saveCodexEnabled(false)
            model.sendPrompt("HTMLを書いて", "selected-qwen-model", attachmentUris = emptyList(), context = context, chatId = chatId)
            assertEquals(chunks.joinToString(""), (model.uiState.value as UiState.Success).outputText)
            assertEquals(RemoteProvider.STRATA, settings.remoteProviderFlow.first())
            assertEquals(selectedBeforeToggle, model.selectedModel.value)
            assertEquals("selected-qwen-model", requests.last().getString("model"))
            assertFalse(requests.last().has("lami_codex"))
            assertFalse(requests.last().has("user"))
        } finally {
            closeModel(vm)
            database.close()
            server.close()
            settings.saveCodexConnectionSettings(previousCodex.connection)
            settings.saveCodexEnabled(previousCodex.enabled)
            settings.saveRemoteProvider(previousProvider)
            RetrofitClient.initialize(selectedServer(previousUrl))
        }
    }

    @Test
    fun `Ollama Codex toggle routes the same model to the bridge or native chat`() = runTest(dispatcher) {
        val nativeRequests = CopyOnWriteArrayList<JSONObject>()
        val codexRequests = CopyOnWriteArrayList<JSONObject>()
        val source = LocalStreamingChatServer(nativeChat = { request, output ->
            nativeRequests += request
            output.write("{\"model\":\"gpt-oss:20b\",\"message\":{\"role\":\"assistant\",\"content\":\"native reply\"},\"done\":true}\n")
            output.flush()
        }) { _, _ -> error("Ollama OFF must use its native API") }
        val bridge = LocalStreamingChatServer { request, output ->
            codexRequests += request
            output.write("data: {\"choices\":[{\"delta\":{\"content\":\"codex reply\"}}]}\n\n")
            output.write("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
            output.flush()
        }
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousUrl = RetrofitClient.currentBaseUrl()
        val previousProvider = settings.remoteProviderFlow.first()
        val previousCodex = settings.codexExecutionSettingsFlow.first()
        var vm: OllamaViewModel? = null
        try {
            settings.saveRemoteProvider(RemoteProvider.OLLAMA)
            settings.saveCodexConnectionSettings(StrataConnectionSettings(bridge.url, "bridge-fixture"))
            settings.saveCodexEnabled(true)
            RetrofitClient.initialize(selectedServer(source.url))
            val model = OllamaViewModel(ChatRepository(FakeMessageDao(), FakeChatDao()),
                ModelPreferenceRepository(FakeModelPreferenceDao()), settings, "gpt-oss:20b", MutableStateFlow(source.url), false)
            vm = model
            advanceUntilIdle()
            model.sendPrompt("PCで作業", "gpt-oss:20b", attachmentUris = emptyList())
            assertEquals("codex reply", (model.uiState.value as UiState.Success).outputText)
            assertEquals("gpt-oss:20b", codexRequests.single().getString("model"))
            assertEquals("ollama", codexRequests.single().getJSONObject("lami_codex").getString("provider"))
            assertEquals(source.url + "/v1/", codexRequests.single().getJSONObject("lami_codex").getString("base_url"))
            assertTrue(nativeRequests.isEmpty())

            model.sendPrompt("次は仕様を相談したい", "gpt-oss:20b", isLiveConversation = true)
            assertEquals("native reply", (model.uiState.value as UiState.Success).outputText)
            val liveSystem = nativeRequests.single().getJSONArray("messages").getJSONObject(0)
            assertEquals("system", liveSystem.getString("role"))
            assertEquals(LIVE_SPECIFICATION_INSTRUCTIONS, liveSystem.getString("content"))
            assertEquals(1, codexRequests.size)

            settings.saveCodexEnabled(false)
            model.sendPrompt("通常の会話", "gpt-oss:20b", attachmentUris = emptyList())
            assertEquals("native reply", (model.uiState.value as UiState.Success).outputText)
            assertEquals(2, nativeRequests.size)
            val nativeRequest = nativeRequests.last()
            assertEquals("gpt-oss:20b", nativeRequest.getString("model"))
            val nativeMessages = nativeRequest.getJSONArray("messages")
            assertEquals("通常の会話", nativeMessages.getJSONObject(nativeMessages.length() - 1).getString("content"))
            assertTrue(nativeRequest.getJSONObject("options").getInt("num_predict") > 0)
            assertFalse(nativeRequest.has("lami_codex"))
            assertEquals(1, codexRequests.size)
            assertEquals(RemoteProvider.OLLAMA, settings.remoteProviderFlow.first())
            assertEquals("gpt-oss:20b", model.selectedModel.value)
        } finally {
            closeModel(vm)
            source.close()
            bridge.close()
            settings.saveCodexConnectionSettings(previousCodex.connection)
            settings.saveCodexEnabled(previousCodex.enabled)
            settings.saveRemoteProvider(previousProvider)
            RetrofitClient.initialize(selectedServer(previousUrl))
        }
    }

    @Test
    fun `server model load exception becomes error state and keeps selected model`() = runTest(dispatcher) {
        val modelPreferenceDao = FakeModelPreferenceDao().apply {
            selected["http://localhost:13511"] = SelectedModel(
                baseUrl = "http://localhost:13511",
                modelName = "saved-server-model",
            )
        }
        val viewModel = OllamaViewModel(
            ChatRepository(
                messageDao = FakeMessageDao(),
                chatDao = FakeChatDao(),
            ),
            ModelPreferenceRepository(modelPreferenceDao),
            SettingsPreferences(RuntimeEnvironment.getApplication()),
            "saved-server-model",
            MutableStateFlow("http://localhost:13511"),
            false,
        ) { _, _ ->
            throw IOException("server disconnected")
        }

        try {
            viewModel.loadAvailableModels()
            advanceUntilIdle()

            val uiState = viewModel.uiState.value
            assertTrue(uiState is UiState.Error)
            assertTrue((uiState as UiState.Error).errorMessage.contains("server disconnected"))
            assertEquals("saved-server-model", viewModel.selectedModel.value)
            assertEquals("saved-server-model", modelPreferenceDao.selected["http://localhost:13511"]?.modelName)
        } finally {
            closeModel(viewModel)
        }
    }

    @Test
    fun `successful model refresh preserves loading streaming and completed inference`() = runTest(dispatcher) {
        assertModelRefreshPreservesInference(succeeds = true)
    }

    @Test
    fun `failed model refresh preserves loading streaming and completed inference`() = runTest(dispatcher) {
        assertModelRefreshPreservesInference(succeeds = false)
    }

    private suspend fun TestScope.assertModelRefreshPreservesInference(succeeds: Boolean) {
        val modelRequests = Channel<String>(Channel.UNLIMITED)
        val modelResponses = LinkedBlockingQueue<Pair<Int, JSONObject>>()
        val chatRequested = CompletableDeferred<Unit>()
        val firstChunk = CountDownLatch(1)
        val finishReply = CountDownLatch(1)
        val prefix = "途中の回答、"
        val suffix = "最後まで生成しました。"
        fun models(vararg names: String): JSONObject = JSONObject().put("models", org.json.JSONArray().apply {
            names.forEach { put(JSONObject().put("name", it)) }
        })
        val server = LocalStreamingChatServer(nativeChat = { _, out ->
            chatRequested.complete(Unit)
            check(firstChunk.await(15, TimeUnit.SECONDS))
            out.appendLine(JSONObject().put("response", prefix).put("done", false).toString())
            out.flush()
            check(finishReply.await(15, TimeUnit.SECONDS))
            out.appendLine(JSONObject().put("response", suffix).put("done", true).toString())
            out.flush()
        }, management = { line, _, _ ->
            if (line.startsWith("POST /api/show ")) {
                200 to JSONObject()
            } else {
                modelRequests.trySend(line).getOrThrow()
                checkNotNull(modelResponses.poll(15, TimeUnit.SECONDS)) { "Model response was not released" }
            }
        })
        server.use {
            withReplyLoggingModel(server.url, RemoteProvider.OLLAMA,
                ChatRepository(FakeMessageDao(), FakeChatDao())) { vm ->
                suspend fun startRefresh() {
                    vm.loadAvailableModels()
                    val request = withContext(Dispatchers.IO) { withTimeout(5_000) { modelRequests.receive() } }
                    assertTrue(request, request.startsWith("GET /api/tags "))
                    assertTrue(vm.isLoadingModels.value)
                }
                suspend fun completeRefresh(vararg names: String, success: Boolean = succeeds) {
                    modelResponses.add(if (success) 200 to models(*names) else 503 to JSONObject())
                    vm.isLoadingModels.first { !it }
                    runCurrent()
                    assertEquals(if (success) names.toList() else emptyList<String>(), vm.availableModels.value.map { it.name })
                }
                try {
                    startRefresh()
                    completeRefresh("fixture-model", success = true)
                    assertEquals("fixture-model", vm.selectedModel.value)

                    // The refresh starts before inference and returns while waiting for the first token.
                    startRefresh()
                    val inference = async { vm.sendPrompt("question", "fixture-model", includeHistory = false) }
                    withContext(Dispatchers.IO) { withTimeout(5_000) { chatRequested.await() } }
                    completeRefresh("fixture-model", "added-model")
                    assertEquals(UiState.Loading, vm.uiState.value)
                    assertEquals(LamiStatus.CONNECTING, vm.lamiAnimationStatus.value)
                    assertEquals(LamiState.Thinking, vm.lamiUiState.value.state)
                    assertTrue(vm.hasActiveRemoteRequest())

                    firstChunk.countDown()
                    assertEquals(UiState.Streaming(prefix), vm.uiState.first { it is UiState.Streaming || it is UiState.Error })
                    val progress = requireNotNull(vm.remoteInferenceProgress.value)

                    // A successful refresh can even remove the currently selected model from the list.
                    startRefresh()
                    completeRefresh()
                    assertEquals(UiState.Streaming(prefix), vm.uiState.value)
                    assertEquals(LamiStatus.THINKING, vm.lamiAnimationStatus.value)
                    assertEquals(LamiState.Speaking(prefix.length), vm.lamiUiState.value.state)
                    assertEquals(prefix, progress.displayText.value)
                    assertFalse(progress.progress.isComplete)
                    assertFalse(inference.isCompleted)
                    if (succeeds) assertNull(vm.selectedModel.value)

                    // This refresh completes after the inference has published its final response.
                    startRefresh()
                    finishReply.countDown()
                    inference.await()
                    val completed = vm.uiState.value as UiState.Success
                    assertEquals(prefix + suffix, completed.outputText)
                    completeRefresh("fixture-model")
                    assertEquals(completed, vm.uiState.value)
                    assertEquals(LamiStatus.TALKING, vm.lamiAnimationStatus.value)
                    assertTrue(progress.progress.isComplete)
                    assertNull(vm.remoteInferenceProgress.value)

                    startRefresh()
                    completeRefresh("fixture-model")
                    assertEquals(completed, vm.uiState.value)

                    // Even if a new inference completes and the UI consumes its result,
                    // the earlier refresh must not claim the shared state again.
                    vm.resetUiState()
                    startRefresh()
                    vm.sendPrompt("another question", "fixture-model", includeHistory = false)
                    assertEquals(prefix + suffix, (vm.uiState.value as UiState.Success).outputText)
                    vm.resetUiState()
                    completeRefresh("fixture-model")
                    assertEquals(UiState.Initial, vm.uiState.value)

                    // A later idle refresh must still publish the normal success or error state.
                    startRefresh()
                    completeRefresh(success = false)
                    assertTrue((vm.uiState.value as UiState.Error).errorMessage.contains("HTTP 503"))
                    startRefresh()
                    completeRefresh("fixture-model", success = true)
                    assertEquals(UiState.Initial, vm.uiState.value)
                } finally {
                    firstChunk.countDown()
                    finishReply.countDown()
                }
            }
        }
    }

    @Test
    fun `changing server clears the old selection even when the new server fails`() = runTest(dispatcher) {
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousTarget = settings.inferenceTargetFlow.first()
        val oldUrl = "http://localhost:13305"
        val newUrl = "http://localhost:18080/v1"
        val baseUrl = MutableStateFlow(oldUrl)
        val preferences = FakeModelPreferenceDao().apply {
            selected[newUrl] = SelectedModel(newUrl, "saved-new-model")
        }
        val newLoadStarted = CompletableDeferred<Unit>()
        val newModels = CompletableDeferred<List<ModelInfo>>()
        var model: OllamaViewModel? = null
        try {
            settings.saveRemoteProvider(RemoteProvider.LEMONADE)
            settings.saveInferenceTarget(InferenceTarget.SERVER)
            val vm = OllamaViewModel(ChatRepository(FakeMessageDao(), FakeChatDao()),
                ModelPreferenceRepository(preferences), settings, null, baseUrl) { url, _ ->
                if (url == oldUrl) listOf(ModelInfo("lemonade-model")) else {
                    newLoadStarted.complete(Unit)
                    newModels.await()
                }
            }
            model = vm
            vm.selectedModel.first { it == "lemonade-model" }
            vm.isLoadingModels.first { !it }

            baseUrl.value = newUrl
            newLoadStarted.await()
            assertTrue(vm.availableModels.value.isEmpty())
            assertNull(vm.selectedModel.value)
            newModels.completeExceptionally(IOException("new server disconnected"))
            vm.uiState.first { it is UiState.Error }

            assertNull(vm.selectedModel.value)
            assertEquals("lemonade-model", preferences.selected[oldUrl]?.modelName)
            assertEquals("saved-new-model", preferences.selected[newUrl]?.modelName)
        } finally {
            closeModel(model)
            settings.saveRemoteProvider(previousProvider)
            settings.saveInferenceTarget(previousTarget)
        }
    }

    @Test
    fun `switching to Strata clears Lemonade models and ignores a late Lemonade response`() = runTest(dispatcher) {
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousTarget = settings.inferenceTargetFlow.first()
        val baseUrl = MutableStateFlow("http://localhost:18080")
        val lateLemonadeModels = CompletableDeferred<List<ModelInfo>>()
        val lemonadeReloadStarted = CompletableDeferred<Unit>()
        val strataLoadStarted = CompletableDeferred<Unit>()
        val strataModels = CompletableDeferred<List<ModelInfo>>()
        var lemonadeLoads = 0
        var model: OllamaViewModel? = null
        try {
            settings.saveRemoteProvider(RemoteProvider.LEMONADE)
            settings.saveInferenceTarget(InferenceTarget.SERVER)
            val vm = OllamaViewModel(ChatRepository(FakeMessageDao(), FakeChatDao()),
                ModelPreferenceRepository(FakeModelPreferenceDao()), settings, null, baseUrl) { _, provider ->
                when (provider) {
                    RemoteProvider.LEMONADE -> if (++lemonadeLoads == 1) {
                        listOf(ModelInfo("lemonade-model"))
                    } else {
                        lemonadeReloadStarted.complete(Unit)
                        lateLemonadeModels.await()
                    }
                    RemoteProvider.STRATA -> {
                        strataLoadStarted.complete(Unit)
                        strataModels.await()
                    }
                    else -> error("Unexpected provider: $provider")
                }
            }
            model = vm
            vm.selectedModel.first { it == "lemonade-model" }
            vm.isLoadingModels.first { !it }
            vm.loadAvailableModels()
            lemonadeReloadStarted.await()

            settings.saveRemoteProvider(RemoteProvider.STRATA)
            strataLoadStarted.await()
            assertTrue(vm.availableModels.value.isEmpty())
            assertNull(vm.selectedModel.value)
            strataModels.complete(listOf(ModelInfo("strata-model")))
            vm.selectedModel.first { it == "strata-model" }
            vm.isLoadingModels.first { !it }

            lateLemonadeModels.complete(listOf(ModelInfo("late-lemonade-model")))
            advanceUntilIdle()
            assertEquals(listOf(ModelInfo("strata-model")), vm.availableModels.value)
            assertEquals("strata-model", vm.selectedModel.value)
        } finally {
            closeModel(model)
            settings.saveRemoteProvider(previousProvider)
            settings.saveInferenceTarget(previousTarget)
        }
    }

    @Test
    fun `live answer tries the same prompt twice and a later turn can answer`() = runTest(dispatcher) {
        val requests = CopyOnWriteArrayList<String>()
        val server = LocalStreamingChatServer { request, out ->
            val messages = request.getJSONArray("messages")
            requests += messages.getJSONObject(messages.length() - 1).getString("content")
            if (requests.size >= 3) {
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"次の回答です。\"}}]}\n\n")
            }
            out.write("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
        }
        val previousUrl = RetrofitClient.currentBaseUrl()
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousStrata = settings.strataConnectionSettingsFlow.first()
        var model: OllamaViewModel? = null
        try {
            val url = server.url
            settings.saveRemoteProvider(RemoteProvider.STRATA)
            settings.saveStrataConnectionSettings(StrataConnectionSettings(url, "fixture-key"))
            RetrofitClient.initialize(selectedServer(url))
            val vm = OllamaViewModel(ChatRepository(FakeMessageDao(), FakeChatDao()),
                ModelPreferenceRepository(FakeModelPreferenceDao()), settings, "fixture-model", MutableStateFlow(url), false)
            model = vm
            advanceUntilIdle()

            var saved = 0
            var started = 0
            var retried = 0
            vm.sendPrompt("今日のニュースは？", "fixture-model", chatId = 1,
                includeHistory = false, isLiveConversation = true, onRequestPrepared = { saved++ },
                onInferenceStarting = { started++ }, onLiveAnswerRetry = { retried++ })
            assertTrue(vm.uiState.value is UiState.Error)
            assertEquals(listOf("今日のニュースは？", "今日のニュースは？"), requests)
            assertEquals(listOf(1, 1, 1), listOf(saved, started, retried))
            assertFalse(vm.hasActiveRemoteRequest())

            vm.sendPrompt("次のニュースは？", "fixture-model", chatId = 1,
                includeHistory = false, isLiveConversation = true)
            assertEquals("次の回答です。", (vm.uiState.value as UiState.Success).outputText)
            assertEquals(listOf("今日のニュースは？", "今日のニュースは？", "次のニュースは？"), requests)
        } finally {
            closeModel(model)
            server.close()
            settings.saveRemoteProvider(previousProvider)
            settings.saveStrataConnectionSettings(previousStrata)
            RetrofitClient.initialize(selectedServer(previousUrl))
        }
    }

    @Test
    fun `web answers bypass Codex and ignore unsolicited tool calls while ordinary Codex requests still work`() = runTest(dispatcher) {
        val pageText = "利用者カードを返却窓口に提示してください。"
        val skill = WebSearchSkill(AgentSkillParser.parse(File("../skills/web-search/SKILL.md").readText()))
        val hit = WebSearchHit("図書館", "https://example.org/library", "利用案内")
        val evidence = WebSearchContext(WebSearchSnapshot("図書館 利用案内", listOf(hit)),
            listOf(WebSearchSource(hit, pageText, WebSearchBodyStatus.READ)), skill)
        val directRequests = CopyOnWriteArrayList<JSONObject>()
        val codexRequests = CopyOnWriteArrayList<JSONObject>()
        val source = LocalStreamingChatServer { request, output ->
            directRequests += request
            output.write("data: {\"choices\":[{\"delta\":{\"content\":\"図書館の利用案内です。\"}}]}\n\n")
            output.write("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"fixture-clock\",\"type\":\"function\",\"function\":{\"name\":\"get_device_time\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n")
        }
        val bridge = LocalStreamingChatServer { request, output ->
            codexRequests += request
            output.write("data: {\"choices\":[{\"delta\":{\"content\":\"依頼を受け付けました。\"},\"finish_reason\":\"stop\"}]}\n\n")
        }
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousStrata = settings.strataConnectionSettingsFlow.first()
        val previousCodex = settings.codexExecutionSettingsFlow.first()
        val previousUrl = RetrofitClient.currentBaseUrl()
        var model: OllamaViewModel? = null
        try {
            settings.saveRemoteProvider(RemoteProvider.STRATA)
            settings.saveStrataConnectionSettings(StrataConnectionSettings(source.url, "fixture-key"))
            settings.saveStrataDeviceTimeSharing(source.url, true)
            settings.saveCodexConnectionSettings(StrataConnectionSettings(bridge.url, "bridge-fixture"))
            settings.saveCodexEnabled(true)
            RetrofitClient.initialize(selectedServer(source.url))
            val history = listOf(
                Message(chatId = 1, message = "図書館の案内を調べて", isSendbyMe = true),
                Message(chatId = 1, message = evidence.finalReply(pageText), isSendbyMe = false),
            )
            val vm = OllamaViewModel(ChatRepository(FakeMessageDao(history), FakeChatDao()),
                ModelPreferenceRepository(FakeModelPreferenceDao()), settings, "fixture-model", MutableStateFlow(source.url), false)
            model = vm
            advanceUntilIdle()

            vm.sendPrompt("図書館の案内を教えて", "fixture-model", chatId = 1, includeHistory = false,
                replyContext = evidence, userTextForDeviceTime = "今何時？")
            assertEquals("図書館の利用案内です。", sanitizeAssistantTextForTts((vm.uiState.value as UiState.Success).outputText))
            assertTrue(codexRequests.isEmpty())
            val request = directRequests.single()
            assertFalse(request.has("tools"))
            assertFalse(request.has("tool_choice"))
            assertFalse(request.has("strata_mcp"))
            val messages = request.getJSONArray("messages")
            assertEquals(2, messages.length())
            assertEquals("system", messages.getJSONObject(0).getString("role"))
            assertFalse(messages.getJSONObject(0).getString("content").contains(pageText))
            assertEquals("user", messages.getJSONObject(1).getString("role"))
            assertTrue(messages.getJSONObject(1).getString("content").contains(pageText))
            assertFalse(messages.toString().contains("端末の現在日時（実測）"))

            vm.sendPrompt("設定画面に検索欄を追加して", "fixture-model", attachmentUris = emptyList(), chatId = 1)
            assertEquals("依頼を受け付けました。", (vm.uiState.value as UiState.Success).outputText)
            val actionRequest = codexRequests.single()
            assertTrue(actionRequest.has("lami_codex"))
            val actionMessages = actionRequest.getJSONArray("messages").toString()
            assertTrue(actionMessages.contains("図書館の案内を調べて"))
            assertFalse(actionMessages.contains(pageText))
            assertEquals(1, directRequests.size)

            settings.saveCodexEnabled(false)
            vm.sendPrompt("今何時？", "fixture-model", attachmentUris = emptyList(), chatId = 1)
            assertEquals(2, directRequests.size)
            val followUp = directRequests.last()
            val followUpMessages = followUp.getJSONArray("messages").toString()
            assertTrue(followUpMessages.contains(pageText))
            assertFalse(followUpMessages.contains("端末の現在日時（実測）"))
            assertFalse(followUp.has("tools"))
            assertEquals(1, codexRequests.size)
        } finally {
            closeModel(model)
            source.close()
            bridge.close()
            settings.saveCodexConnectionSettings(previousCodex.connection)
            settings.saveCodexEnabled(previousCodex.enabled)
            settings.saveStrataDeviceTimeSharing(source.url, false)
            settings.saveStrataConnectionSettings(previousStrata)
            settings.saveRemoteProvider(previousProvider)
            RetrofitClient.initialize(selectedServer(previousUrl))
        }
    }

    @Test
    fun `Strata receives shared skill evidence once and streams prose before source finalization`() = runTest(dispatcher) {
        val finish = CountDownLatch(1)
        val requests = CopyOnWriteArrayList<JSONObject>()
        val server = LocalStreamingChatServer { request, out ->
            requests += request
            out.write("data: {\"choices\":[{\"delta\":{\"content\":\"確認した資料では、\"},\"finish_reason\":null}]}\n\n")
            out.flush()
            check(finish.await(15, TimeUnit.SECONDS))
            out.write("data: {\"choices\":[{\"delta\":{\"content\":\"午前9時に開館します。\"},\"finish_reason\":null}]}\n\n")
            out.write("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
        }
        val url = server.url
        val previousUrl = RetrofitClient.currentBaseUrl()
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousStrata = settings.strataConnectionSettingsFlow.first()
        var model: OllamaViewModel? = null
        try {
            settings.saveRemoteProvider(RemoteProvider.STRATA)
            settings.saveStrataConnectionSettings(StrataConnectionSettings(url, "fixture-key"))
            RetrofitClient.initialize(selectedServer(url))
            val vm = OllamaViewModel(ChatRepository(FakeMessageDao(), FakeChatDao()),
                ModelPreferenceRepository(FakeModelPreferenceDao()), settings, "fixture-model", MutableStateFlow(url), false)
            model = vm
            advanceUntilIdle()
            val skill = WebSearchSkill(AgentSkillParser.parse(File("../skills/web-search/SKILL.md").readText()))
            val hit = WebSearchHit("図書館", "https://example.org/library", "検索結果の説明")
            val evidence = WebSearchContext(WebSearchSnapshot("図書館 開館時間", listOf(hit)),
                listOf(WebSearchSource(hit, "開館時間は午前9時です。", WebSearchBodyStatus.READ)), skill)
            val firstText = CompletableDeferred<String>()
            val observer = launch { vm.uiState.collect { state ->
                if (state is UiState.Streaming) firstText.complete(state.partialText)
                if (state is UiState.Error) firstText.completeExceptionally(AssertionError(state.errorMessage))
            } }
            val generation = async { vm.sendPrompt("図書館の開館時間をネットで調べて", "fixture-model", replyContext = evidence) }
            assertEquals("確認した資料では、", firstText.await())
            val progress = requireNotNull(vm.remoteInferenceProgress.value)
            assertEquals("確認した資料では、", progress.displayText.value)
            assertFalse(progress.progress.isComplete)
            assertFalse(generation.isCompleted)
            assertEquals(1, requests.size)
            val request = requests.single()
            assertFalse("The inference server must not run a second search", request.has("strata_mcp"))
            val messages = request.getJSONArray("messages")
            val system = messages.getJSONObject(0)
            assertEquals("system", system.getString("role"))
            assertTrue(system.getString("content").contains(skill.instructions.trimEnd()))
            assertFalse(system.getString("content").contains("開館時間は午前9時です。"))
            val user = messages.getJSONObject(messages.length() - 1)
            assertEquals("user", user.getString("role"))
            assertTrue(user.getString("content").contains("開館時間は午前9時です。"))
            finish.countDown()
            generation.await()
            val answer = (vm.uiState.value as UiState.Success).outputText
            assertEquals(1, answer.split(WEB_SEARCH_SOURCE_DELIMITER).size - 1)
            assertTrue(answer.contains(hit.url))
            assertEquals("確認した資料では、午前9時に開館します。", sanitizeAssistantTextForTts(answer))
            assertEquals("stop", vm.latestInferenceStats.value?.finishReason)
            assertNull(vm.remoteInferenceProgress.value)
            assertTrue(progress.progress.isComplete)
            assertEquals(1, requests.size)
            observer.cancel()
        } finally {
            finish.countDown()
            closeModel(model)
            server.close()
            settings.saveRemoteProvider(previousProvider)
            settings.saveStrataConnectionSettings(previousStrata)
            RetrofitClient.initialize(selectedServer(previousUrl))
        }
    }
}

internal class FakeChatDao : ChatDao {
    override suspend fun upsertChat(chat: Chat): Long = 1L
    override fun getAllChats() = flowOf(emptyList<Chat>())
    override suspend fun getChatById(chatId: Int): Chat? = null
    override suspend fun updateChatTitle(chatId: Int, title: String, newSource: String, expectedSource: String): Int = 0
    override suspend fun deleteChatIfStillEmptyTempPlaceholder(chatId: Int, expectedSource: String): Int = 0
    override suspend fun deleteEmptyTempPlaceholderChats(expectedSource: String): Int = 0
    override suspend fun enqueueChatAttachments(chatId: Int) = Unit
    override suspend fun deleteChatRow(chat: Chat) = Unit
}

internal class FakeMessageDao(private val initial: List<Message> = emptyList()) : MessageDao {
    override suspend fun chatExists(chatId: Int): Boolean = true
    override suspend fun insertMessageRow(message: Message): Long = 1L
    override fun getAllMessages(chatId: Int) = flowOf(initial)
    override fun observeHistoryPreviews(chatId: Int) = getAllMessages(chatId)
    override suspend fun getRecentModelMessageRows(chatId: Int, limit: Int, calendarPrefix: String, maxBodyBytes: Long): List<ChatMessageRow> =
        initial.filter { row ->
            row.chatId == chatId && row.message.isNotBlank() &&
                (row.isSendbyMe || row.status == MessageStatus.COMPLETED && row.localSourceSummary?.startsWith(calendarPrefix) != true)
        }.takeLast(limit)
            .map { ChatMessageRow(it, it.message.toByteArray().size.toLong()) }

    override suspend fun readHistoryBodyChunk(messageId: Int, offset: Long, length: Int): ByteArray? = null

    override suspend fun readOriginalResponseChunk(messageId: Int, offset: Long, length: Int): ByteArray? = null

    override suspend fun getMessageRowById(messageId: Int): ChatMessageRow? = null

    override suspend fun getFirstMessageRow(chatId: Int, userOnly: Boolean): ChatMessageRow? = null
    override suspend fun updateMessage(message: Message) = Unit
    override suspend fun transitionAssistantMessageStatus(
        messageId: Int,
        expectedStatuses: List<String>,
        newStatus: String,
        errorCode: String?,
        updatedAtEpochMs: Long,
    ): Int = 0
    override suspend fun updateAssistantMessageContentIfStatus(
        messageId: Int,
        expectedStatus: String,
        message: String,
        updatedAtEpochMs: Long,
    ): Int = 0
    override suspend fun completeInFlightAssistantMessage(
        messageId: Int,
        message: String,
        updatedAtEpochMs: Long,
        originalResponse: String?,
    ): Int = 0
    override suspend fun failInFlightAssistantMessage(
        messageId: Int,
        message: String?,
        errorCode: String,
        updatedAtEpochMs: Long,
    ): Int = 0
    override suspend fun interruptInFlightAssistantMessagesAfterRestart(
        processStartedAtEpochMs: Long,
        updatedAtEpochMs: Long,
    ): Int = 0
    override suspend fun countMessages(chatId: Int): Int = 0
    override suspend fun getFirstUserMessage(chatId: Int): Message? = null
    override suspend fun getFirstNonEmptyMessage(chatId: Int): Message? = null
    override suspend fun getLatestMessagesByChatIds(chatIds: List<Int>): List<ChatLatestMessage> = emptyList()
    override suspend fun deleteMessage(message: Message) = Unit
}

internal class FakeModelPreferenceDao : ModelPreferenceDao {
    val selected = linkedMapOf<String, SelectedModel>()

    override suspend fun getByBaseUrl(baseUrl: String): SelectedModel? = selected[baseUrl]
    override suspend fun upsert(model: SelectedModel) {
        selected[model.baseUrl] = model
    }

    override suspend fun deleteByBaseUrl(baseUrl: String) {
        selected.remove(baseUrl)
    }

    override suspend fun getAllBaseUrls(): List<String> = selected.keys.toList()
    override suspend fun deleteAllExcept(baseUrls: List<String>) {
        selected.keys.retainAll(baseUrls.toSet())
    }

    override suspend fun clearAll() {
        selected.clear()
    }
}
