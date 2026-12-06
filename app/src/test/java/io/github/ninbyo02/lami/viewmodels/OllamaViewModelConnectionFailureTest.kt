package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.UiState
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.repository.BaseUrlProvider
import io.github.ninbyo02.lami.skills.AgentSkillParser
import io.github.ninbyo02.lami.skills.web.WebSearchContext
import io.github.ninbyo02.lami.skills.web.WebSearchSkill
import io.github.ninbyo02.lami.skills.web.WebSearchHit
import io.github.ninbyo02.lami.skills.web.WebSearchSnapshot
import io.github.ninbyo02.lami.skills.web.WebSearchSource
import io.github.ninbyo02.lami.skills.web.WebSearchBodyStatus
import io.github.ninbyo02.lami.tts.WEB_SEARCH_SOURCE_DELIMITER
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.Assert.assertFalse
import io.github.ninbyo02.lami.db.dao.ChatDao
import io.github.ninbyo02.lami.db.dao.ChatLatestMessage
import io.github.ninbyo02.lami.db.dao.MessageDao
import io.github.ninbyo02.lami.db.dao.ModelPreferenceDao
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.SelectedModel
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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
        fun urls(address: String) = object : BaseUrlProvider {
            override suspend fun getActiveOrFirst() = address.takeIf(String::isNotBlank)?.let { BaseUrl(url = it, isActive = true) }
            override suspend fun getAll() = listOfNotNull(getActiveOrFirst())
            override suspend fun replaceAll(baseUrls: List<BaseUrl>, refreshActive: Boolean) = Unit
        }
        val previousUrl = RetrofitClient.currentBaseUrl()
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousCodex = settings.codexExecutionSettingsFlow.first()
        settings.saveRemoteProvider(RemoteProvider.STRATA)
        var vm: OllamaViewModel? = null
        try {
            settings.saveCodexConnectionSettings(StrataConnectionSettings(server.url, "fixture-codex"))
            settings.saveCodexEnabled(true)
            RetrofitClient.initialize(urls(server.url))
            val model = OllamaViewModel(ChatRepository(FakeMessageDao(), FakeChatDao()),
                ModelPreferenceRepository(FakeModelPreferenceDao()), settings, "selected-qwen-model", MutableStateFlow(server.url), false)
            vm = model
            advanceUntilIdle()
            model.sendPrompt("HTMLを書いて", "selected-qwen-model", conversationId = "fixture-phone:403")
            assertEquals(chunks.joinToString(""), (model.uiState.value as UiState.Success).outputText)
            assertEquals("fixture-phone:403", requests.single().getString("user"))
            assertEquals("selected-qwen-model", requests.single().getString("model"))
            assertEquals("strata", requests.single().getJSONObject("lami_codex").getString("provider"))
            assertFalse(requests.single().has("tools"))
            val selectedBeforeToggle = model.selectedModel.value
            settings.saveCodexEnabled(false)
            model.sendPrompt("HTMLを書いて", "selected-qwen-model", conversationId = "fixture-phone:403")
            assertEquals(chunks.joinToString(""), (model.uiState.value as UiState.Success).outputText)
            assertEquals(RemoteProvider.STRATA, settings.remoteProviderFlow.first())
            assertEquals(selectedBeforeToggle, model.selectedModel.value)
            assertEquals("selected-qwen-model", requests.last().getString("model"))
            assertFalse(requests.last().has("lami_codex"))
        } finally {
            closeModel(vm)
            server.close()
            settings.saveCodexConnectionSettings(previousCodex.connection)
            settings.saveCodexEnabled(previousCodex.enabled)
            settings.saveRemoteProvider(previousProvider)
            RetrofitClient.initialize(urls(previousUrl))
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
        fun urls(address: String) = object : BaseUrlProvider {
            override suspend fun getActiveOrFirst() = BaseUrl(url = address, isActive = true)
            override suspend fun getAll() = listOf(getActiveOrFirst())
            override suspend fun replaceAll(baseUrls: List<BaseUrl>, refreshActive: Boolean) = Unit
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
            RetrofitClient.initialize(urls(source.url))
            val model = OllamaViewModel(ChatRepository(FakeMessageDao(), FakeChatDao()),
                ModelPreferenceRepository(FakeModelPreferenceDao()), settings, "gpt-oss:20b", MutableStateFlow(source.url), false)
            vm = model
            advanceUntilIdle()
            model.sendPrompt("PCで作業", "gpt-oss:20b", conversationId = "phone:ollama")
            assertEquals("codex reply", (model.uiState.value as UiState.Success).outputText)
            assertEquals("gpt-oss:20b", codexRequests.single().getString("model"))
            assertEquals("ollama", codexRequests.single().getJSONObject("lami_codex").getString("provider"))
            assertEquals(source.url + "/v1/", codexRequests.single().getJSONObject("lami_codex").getString("base_url"))
            assertTrue(nativeRequests.isEmpty())
            settings.saveCodexEnabled(false)
            model.sendPrompt("通常の会話", "gpt-oss:20b", conversationId = "phone:ollama")
            assertEquals("native reply", (model.uiState.value as UiState.Success).outputText)
            assertEquals("gpt-oss:20b", nativeRequests.single().getString("model"))
            val nativeRequest = nativeRequests.single()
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
            RetrofitClient.initialize(urls(previousUrl))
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
        fun provider(address: String) = object : BaseUrlProvider {
            override suspend fun getActiveOrFirst() = address.takeIf(String::isNotBlank)?.let { BaseUrl(url = it, isActive = true) }
            override suspend fun getAll() = listOfNotNull(getActiveOrFirst())
            override suspend fun replaceAll(baseUrls: List<BaseUrl>, refreshActive: Boolean) = Unit
        }
        val previousUrl = RetrofitClient.currentBaseUrl()
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousStrata = settings.strataConnectionSettingsFlow.first()
        var model: OllamaViewModel? = null
        try {
            settings.saveRemoteProvider(RemoteProvider.STRATA)
            settings.saveStrataConnectionSettings(StrataConnectionSettings(url, "fixture-key"))
            RetrofitClient.initialize(provider(url))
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
            assertFalse(generation.isCompleted)
            assertEquals(1, requests.size)
            val request = requests.single()
            assertFalse("The inference server must not run a second search", request.has("strata_mcp"))
            val sent = request.getJSONArray("messages").getJSONObject(0).getString("content")
            assertTrue(sent.contains(skill.instructions))
            assertTrue(sent.contains("開館時間は午前9時です。"))
            finish.countDown()
            generation.await()
            val answer = (vm.uiState.value as UiState.Success).outputText
            assertEquals(1, answer.split(WEB_SEARCH_SOURCE_DELIMITER).size - 1)
            assertTrue(answer.contains(hit.url))
            assertEquals("確認した資料では、午前9時に開館します。", sanitizeAssistantTextForTts(answer))
            assertEquals("stop", vm.latestInferenceStats.value?.finishReason)
            assertEquals(1, requests.size)
            observer.cancel()
        } finally {
            finish.countDown()
            closeModel(model)
            server.close()
            settings.saveRemoteProvider(previousProvider)
            settings.saveStrataConnectionSettings(previousStrata)
            RetrofitClient.initialize(provider(previousUrl))
        }
    }
}

private class FakeChatDao : ChatDao {
    override suspend fun insertChat(chat: Chat): Long = 1L
    override fun getAllChats() = flowOf(emptyList<Chat>())
    override suspend fun getChatById(chatId: Int): Chat? = null
    override suspend fun updateChatTitle(chatId: Int, title: String, newSource: String, expectedSource: String): Int = 0
    override suspend fun deleteChatIfStillEmptyTempPlaceholder(chatId: Int, expectedSource: String): Int = 0
    override suspend fun deleteEmptyTempPlaceholderChats(expectedSource: String): Int = 0
    override suspend fun deleteChat(chat: Chat) = Unit
}

private class FakeMessageDao : MessageDao {
    override suspend fun insertMessage(message: Message) = Unit
    override suspend fun insertMessageAndReturnId(message: Message): Long = 1L
    override fun getAllMessages(chatId: Int) = flowOf(emptyList<Message>())
    override suspend fun getMessageById(messageId: Int): Message? = null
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

private class FakeModelPreferenceDao : ModelPreferenceDao {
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
