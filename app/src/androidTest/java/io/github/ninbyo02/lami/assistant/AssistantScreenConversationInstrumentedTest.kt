package io.github.ninbyo02.lami.assistant

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordDetection
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.entity.ServerHost
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.util.ChatCameraCapture
import io.github.ninbyo02.lami.viewmodels.RemoteChatAttachmentTransportInstrumentedTest.LoopbackBackend
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AssistantSystemScreenInstrumentedTest {
    @Test
    fun androidAssistantReceivesTheScreenBeforeTheChatOpens() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("assistantSystemScreenAudit") == "true")
        val context = instrumentation.targetContext
        assertTrue("LAMI must be the selected assistant on the audit device", LamiVoiceInteractionService.isSelected(context))
        val automation = instrumentation.uiAutomation
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("am start -W -a ${Settings.ACTION_SETTINGS}")).use { it.readBytes() }
        withTimeout(15_000) {
            while (automation.rootInActiveWindow?.packageName?.toString() != "com.android.settings") {
                delay(100)
            }
        }
        automation.waitForIdle(500, 5_000)
        val reference = checkNotNull(automation.takeScreenshot()).let { original ->
            checkNotNull(original.copy(Bitmap.Config.ARGB_8888, false)).also { original.recycle() }
        }
        val previousId = IntegratedAssistantRequests.state.value.latestId
        val captured = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            withTimeout(20_000) {
                IntegratedAssistantRequests.state.first { it.latestId > previousId && (it.pending != null || it.active != null) }
            }
        }
        try {
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("input keyevent KEYCODE_ASSIST")).use { it.readBytes() }
            val state = captured.await()
            val request = checkNotNull(state.active ?: state.pending)
            val screenText = checkNotNull(request.screen?.textAt(SystemClock.elapsedRealtime())) {
                "Android did not deliver the focused activity's text structure"
            }
            assertTrue("The text must describe Android Settings", listOf("Settings", "Network & internet", "設定", "ネットワークとインターネット")
                .any { screenText.contains(it, ignoreCase = true) })
            if (InstrumentationRegistry.getArguments().getString("assistantTextOnlyAudit") == "true") {
                assertNull("Disabled screenshot permission must still allow text", request.screen?.imageAt(SystemClock.elapsedRealtime()))
                IntegratedAssistantRequests.cancel(request.id)
                return@runBlocking
            }
            val original = checkNotNull(request.screen?.imageAt(SystemClock.elapsedRealtime())) {
                "Android did not deliver the foreground screenshot"
            }
            val screenshot = checkNotNull(original.copy(Bitmap.Config.ARGB_8888, false))
            IntegratedAssistantRequests.cancel(request.id)
            val saved = ChatCameraCapture.saveAssistantScreen(context, original)
            try {
                assertTrue(ChatCameraCapture.isAssistantScreen(context, saved))
                assertTrue(ChatCameraCapture.isReady(context, saved))
                // Compare the main screen area, allowing status bars and system animations to differ.
                var difference = 0.0
                var count = 0
                for (y in 2..8) for (x in 1..9) {
                    val before = reference.getPixel(reference.width * x / 10, reference.height * y / 10)
                    val after = screenshot.getPixel(screenshot.width * x / 10, screenshot.height * y / 10)
                    difference += (abs(Color.red(before) - Color.red(after)) +
                        abs(Color.green(before) - Color.green(after)) + abs(Color.blue(before) - Color.blue(after))) / 3.0
                    count++
                }
                assertTrue("The received screenshot must depict the foreground app", difference / count < 45.0)
            } finally {
                ChatCameraCapture.delete(context, saved)
                screenshot.recycle()
            }
        } finally {
            captured.cancel()
            IntegratedAssistantRequests.cancelLatest()
            reference.recycle()
        }
    }
}

@RunWith(AndroidJUnit4::class)
class AssistantScreenConversationInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test(timeout = 150_000)
    fun screenQuestionSendsTheCapturedImageAndPersistsTheAnswer() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("assistantScreenAudit") == "true")
        val context = instrumentation.targetContext
        val appDb = AppDatabase.getDatabase(context)
        val chats = ChatDatabase.getDatabase(context)
        val urls = appDb.baseUrlDao()
        val settings = SettingsPreferences(context)
        val previousEndpoint = runBlocking { urls.getActive() }
        val previousTarget = runBlocking { settings.inferenceTargetFlow.first() }
        val previousTts = runBlocking { settings.ttsEnabledFlow.first() }
        val previousCodexEnabled = runBlocking { settings.codexExecutionSettingsFlow.first().enabled }
        val hostId = UUID.randomUUID().toString()
        val title = "Assistant screen $hostId"
        val question = "この画面を説明して"
        val reply = "赤いテスト画面です。"
        LoopbackBackend(advertiseModel = true, streamingReply = { reply }).use { backend ->
            val chat = runBlocking {
                settings.saveInferenceTarget(InferenceTarget.SERVER)
                settings.setTtsEnabled(false)
                settings.saveCodexEnabled(false)
                appDb.serverProfileDao().saveHost(ServerHost(hostId, title, "127.0.0.1", "off"))
                val endpoint = urls.insert(BaseUrl(url = backend.origin, hostId = hostId,
                    provider = RemoteProvider.OPENAI_COMPATIBLE.storageValue)).toInt()
                urls.setActive(endpoint)
                Chat(title = title).let { it.copy(chatId = chats.chatDao().insertChat(it).toInt()) }
            }
            val image = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    val drawer = compose.onNodeWithContentDescription("チャット一覧")
                    compose.waitUntil(30_000) { drawer.isDisplayed() }
                    drawer.performClick()
                    val item = compose.onNodeWithText(title)
                    compose.waitUntil(30_000) { item.isDisplayed() }
                    item.performClick()
                    compose.waitUntil(30_000) { compose.onNodeWithTag("chat-composer-input").isDisplayed() }
                    compose.waitUntil(30_000) {
                        runBlocking { appDb.modelPreferenceDao().getByBaseUrl(backend.origin)?.modelName } == "remote-attachment-model"
                    }
                    instrumentation.runOnMainSync {
                        // The system test covers Activity handoff. Start with a completed
                        // voice recognition here so the model request remains deterministic.
                        val screen = checkNotNull(AssistantScreenHandoff.consume(AssistantScreenHandoff.issue(image)))
                        IntegratedAssistantRequests.requestFromWakeWord(WakeWordDetection(question), screen)
                    }
                    compose.waitUntil(30_000) { backend.chatRequests.isNotEmpty() }
                    val request = checkNotNull(backend.chatRequests.poll()) {
                        "The screen question did not reach the selected model"
                    }
                    val messages = request.body.getJSONArray("messages")
                    val parts = messages.getJSONObject(messages.length() - 1).getJSONArray("content")
                    val imagePart = (0 until parts.length()).map(parts::getJSONObject)
                        .single { it.getString("type") == "image_url" }
                    val url = imagePart.getJSONObject("image_url").getString("url")
                    assertTrue(url.startsWith("data:image/jpeg;base64,"))
                    val jpeg = Base64.decode(url.substringAfter(','), Base64.DEFAULT)
                    val decoded = checkNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size))
                    val center = try { decoded.getPixel(decoded.width / 2, decoded.height / 2) } finally { decoded.recycle() }
                    assertTrue(Color.red(center) > 200 && Color.green(center) < 40)
                    val text = (0 until parts.length()).map(parts::getJSONObject)
                        .single { it.getString("type") == "text" }.getString("text")
                    assertTrue(text.contains(question))
                    assertTrue(text.contains("スマートフォンの画面"))
                    compose.waitUntil(30_000) {
                        val rows = runBlocking { chats.messageDao().getAllMessages(chat.chatId).first() }
                        rows.size >= 2 && rows.last().status == MessageStatus.COMPLETED
                    }
                    val rows = runBlocking { chats.messageDao().getAllMessages(chat.chatId).first() }
                    assertEquals(question, rows.first().message)
                    assertTrue(rows.first().attachmentUriString != null || rows.first().attachmentUriStringsJson != null)
                    assertEquals(reply, rows.last().message)
                    assertTrue(backend.chatRequests.isEmpty())
                    compose.waitUntil(10_000) { compose.onNodeWithContentDescription("Send Button").isDisplayed() }
                    compose.waitForIdle()

                    // A reading question can use structured text without sending an available image.
                    val readingQuestion = "画面の文字を読んで"
                    val visibleText = "Display\nBrightness level"
                    instrumentation.runOnMainSync {
                        val screen = checkNotNull(AssistantScreenHandoff.consume(AssistantScreenHandoff.issue(image, visibleText)))
                        IntegratedAssistantRequests.requestFromWakeWord(WakeWordDetection(readingQuestion), screen)
                    }
                    compose.waitUntil(30_000) { backend.chatRequests.isNotEmpty() }
                    val readingRequest = checkNotNull(backend.chatRequests.poll())
                    val readingMessages = readingRequest.body.getJSONArray("messages")
                    val content = readingMessages.getJSONObject(readingMessages.length() - 1).get("content")
                    val readingPrompt = if (content is org.json.JSONArray) {
                        val textParts = (0 until content.length()).map(content::getJSONObject)
                        assertTrue(textParts.all { it.getString("type") == "text" })
                        textParts.joinToString("\n") { it.getString("text") }
                    } else content.toString()
                    assertTrue(readingPrompt.contains(readingQuestion))
                    assertTrue(readingPrompt.contains("Brightness level"))
                    assertTrue(readingPrompt.contains("画像は添付されていません"))
                    compose.waitUntil(30_000) {
                        val updated = runBlocking { chats.messageDao().getAllMessages(chat.chatId).first() }
                        updated.size >= 4 && updated.last().status == MessageStatus.COMPLETED
                    }
                    val updated = runBlocking { chats.messageDao().getAllMessages(chat.chatId).first() }
                    assertEquals(readingQuestion, updated[updated.lastIndex - 1].message)
                    assertEquals(reply, updated.last().message)
                }
            } finally {
                image.recycle()
                IntegratedAssistantRequests.cancelLatest()
                runBlocking {
                    chats.chatDao().deleteChat(chat)
                    appDb.serverProfileDao().deleteHost(hostId)
                    previousEndpoint?.let { urls.setActive(it.id) }
                    settings.saveInferenceTarget(previousTarget)
                    settings.setTtsEnabled(previousTts)
                    settings.saveCodexEnabled(previousCodexEnabled)
                }
            }
        }
    }
}
