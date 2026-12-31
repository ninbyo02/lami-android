package io.github.ninbyo02.lami.viewmodels

import androidx.lifecycle.viewModelScope
import io.github.ninbyo02.lami.UiState
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.repository.BaseUrlProvider
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.BufferedWriter
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class StrataDeviceTimeSharingTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `ordinary and generated prompts do not enable device time even with sharing on`() = runTest(dispatcher) {
        val requests = CopyOnWriteArrayList<JSONObject>()
        LocalStreamingChatServer { request, output ->
            requests += request
            output.writeChunk(JSONObject().put("content", "確認しました。"))
        }.use { server ->
            withStrataModel(server.url) { vm, settings ->
                settings.saveStrataDeviceTimeSharing(server.url, true)
                vm.sendPrompt("時計の歴史を教えてください", "fixture-model", includeHistory = false)
                assertEquals("確認しました。", (vm.uiState.value as UiState.Success).outputText)
                vm.sendPrompt("今何時？", "fixture-model", includeHistory = false, userTextForDeviceTime = null)
                assertEquals("確認しました。", (vm.uiState.value as UiState.Success).outputText)
            }
        }

        assertEquals(2, requests.size)
        assertTrue(requests.none { it.has("tools") || it.has("tool_choice") })
    }

    @Test
    fun `server tool calls do not continue a turn without authorization`() = runTest(dispatcher) {
        val requests = CopyOnWriteArrayList<JSONObject>()
        LocalStreamingChatServer { request, output ->
            requests += request
            val delta = JSONObject().put("content", "回答です。")
                .put("tool_calls", JSONArray().put(JSONObject().put("index", 0)))
            output.writeChunk(delta, finishReason = "tool_calls")
        }.use { server ->
            withStrataModel(server.url) { vm, settings ->
                val otherUrl = "${server.url}/other"
                try {
                    assertFalse(settings.strataDeviceTimeSharingFlow(server.url).first())
                    settings.saveStrataDeviceTimeSharing(otherUrl, true)
                    vm.sendPrompt("今何時？", "fixture-model", includeHistory = false)
                    assertEquals("回答です。", (vm.uiState.value as UiState.Success).outputText)

                    settings.saveStrataDeviceTimeSharing(server.url, true)
                    vm.sendPrompt("富士山の標高は？", "fixture-model", includeHistory = false)
                    assertEquals("回答です。", (vm.uiState.value as UiState.Success).outputText)

                    settings.saveStrataDeviceTimeSharing(server.url, false)
                    vm.sendPrompt("今何時？", "fixture-model", includeHistory = false)
                    assertEquals("回答です。", (vm.uiState.value as UiState.Success).outputText)
                } finally {
                    settings.saveStrataDeviceTimeSharing(otherUrl, false)
                }
            }
        }

        assertEquals(3, requests.size)
        assertTrue(requests.none { it.has("tools") || it.has("tool_choice") })
    }

    @Test
    fun `an authorized time question returns the current device time and zone to Strata`() = runTest(dispatcher) {
        val requests = CopyOnWriteArrayList<JSONObject>()
        LocalStreamingChatServer { request, output ->
            requests += request
            if (request.has("tools")) {
                val toolName = request.getJSONArray("tools").getJSONObject(0)
                    .getJSONObject("function").getString("name")
                val call = JSONObject().put("index", 0).put("id", "time_request").put("type", "function")
                    .put("function", JSONObject().put("name", toolName).put("arguments", "{"))
                output.writeChunk(
                    JSONObject().put("content", "確認します。").put("tool_calls", JSONArray().put(call)),
                    finishReason = null,
                )
                val finalFragment = JSONObject().put("index", 0)
                    .put("function", JSONObject().put("arguments", "}"))
                output.writeChunk(
                    JSONObject().put("tool_calls", JSONArray().put(finalFragment)),
                    finishReason = "tool_calls",
                )
            } else {
                output.writeChunk(JSONObject().put("content", "端末時刻を確認しました。"))
            }
        }.use { server ->
            withStrataModel(server.url) { vm, settings ->
                settings.saveStrataDeviceTimeSharing("${server.url}/", true)
                val before = Instant.now().truncatedTo(ChronoUnit.SECONDS)
                vm.sendPrompt("今何時？", "fixture-model", includeHistory = false)
                assertEquals("確認します。\n\n端末時刻を確認しました。", (vm.uiState.value as UiState.Success).outputText)

                assertEquals(2, requests.size)
                assertTrue(requests[0].has("tools"))
                assertFalse(requests[1].has("tools"))
                val messages = requests[1].getJSONArray("messages")
                val assistant = messages.getJSONObject(messages.length() - 2)
                assertEquals("確認します。", assistant.getString("content"))
                val function = assistant.getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function")
                assertEquals("{}", function.getString("arguments"))
                val result = messages.getJSONObject(messages.length() - 1)
                assertEquals("tool", result.getString("role"))
                assertEquals("time_request", result.getString("tool_call_id"))
                val reading = JSONObject(result.getString("content"))
                val timestamp = OffsetDateTime.parse(reading.getString("timestamp"))
                val zone = ZoneId.systemDefault()
                assertEquals(zone.id, reading.getString("time_zone"))
                assertEquals(zone.rules.getOffset(timestamp.toInstant()), timestamp.offset)
                assertTrue(timestamp.toInstant() in before..Instant.now())
            }
        }
    }

    private suspend fun withStrataModel(
        url: String,
        test: suspend (OllamaViewModel, SettingsPreferences) -> Unit,
    ) {
        val settings = SettingsPreferences(RuntimeEnvironment.getApplication())
        val previousProvider = settings.remoteProviderFlow.first()
        val previousConnection = settings.strataConnectionSettingsFlow.first()
        val previousCodex = settings.codexExecutionSettingsFlow.first().enabled
        val previousUrl = RetrofitClient.currentBaseUrl()
        var model: OllamaViewModel? = null
        try {
            settings.saveRemoteProvider(RemoteProvider.STRATA)
            settings.saveStrataConnectionSettings(StrataConnectionSettings(url))
            settings.saveCodexEnabled(false)
            RetrofitClient.initialize(selectedServer(url))
            val viewModel = OllamaViewModel(
                ChatRepository(FakeMessageDao(), FakeChatDao()),
                ModelPreferenceRepository(FakeModelPreferenceDao()),
                settings, "fixture-model", MutableStateFlow(url), shouldAutoLoadModels = false,
            )
            model = viewModel
            test(viewModel, settings)
        } finally {
            model?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
            settings.saveStrataDeviceTimeSharing(url, false)
            settings.saveRemoteProvider(previousProvider)
            settings.saveStrataConnectionSettings(previousConnection)
            settings.saveCodexEnabled(previousCodex)
            RetrofitClient.initialize(selectedServer(previousUrl))
        }
    }

    private fun selectedServer(url: String) = BaseUrlProvider {
        listOfNotNull(url.takeIf(String::isNotBlank)?.let { BaseUrl(url = it, isActive = true) })
    }

    private fun BufferedWriter.writeChunk(delta: JSONObject, finishReason: String? = "stop") {
        val choice = JSONObject().put("delta", delta).put("finish_reason", finishReason)
        write("data: ${JSONObject().put("choices", JSONArray().put(choice))}\n\n")
    }
}
