package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed as isViewDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageErrorCode
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.entity.ServerHost
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.viewmodels.RemoteChatAttachmentTransportInstrumentedTest.LoopbackBackend
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.containsString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EmulatorChatSmokeInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val database get() = ChatDatabase.getDatabase(context)
    private lateinit var title: String

    @Before
    fun requireSmokeRun() {
        val runId = InstrumentationRegistry.getArguments().getString("chatSmokeId")
        assumeTrue("Run with scripts/emulator.sh chat-smoke", !runId.isNullOrBlank())
        check(context.packageName.endsWith(".emulatorsmoke")) { "The smoke APK must have an isolated app ID" }
        title = "Emulator chat smoke $runId"
    }

    @Test
    fun sendsStopsAndResends() {
        val releaseStream = CountDownLatch(1)
        val replyCount = AtomicInteger()
        val appDatabase = AppDatabase.getDatabase(context)
        val urls = appDatabase.baseUrlDao()
        val previousEndpoint = runBlocking { urls.getActive() }

        LoopbackBackend(
            advertiseModel = true,
            beforeStreamEnd = { releaseStream.await() },
            streamingReply = { if (replyCount.incrementAndGet() == 1) PARTIAL_REPLY else COMPLETE_REPLY },
        ).use { backend ->
            val chat = runBlocking {
                Chat(title = title).let { it.copy(chatId = database.chatDao().insertChat(it).toInt()) }
            }
            var historyReady = false
            try {
                runBlocking {
                    val settings = SettingsPreferences(context)
                    settings.saveInferenceTarget(InferenceTarget.SERVER)
                    settings.setTtsEnabled(false)
                    settings.saveCodexEnabled(false)
                    appDatabase.serverProfileDao().saveHost(ServerHost(title, title, "127.0.0.1", "off"))
                    val endpointId = urls.insert(BaseUrl(
                        url = backend.origin,
                        hostId = title,
                        provider = RemoteProvider.OPENAI_COMPATIBLE.storageValue,
                    )).toInt()
                    urls.setActive(endpointId)
                }
                ActivityScenario.launch(MainActivity::class.java).use {
                    openChatFromHistory()
                    sendPrompt()
                    assertPromptReceived(backend)

                    awaitMessages(chat) { messages ->
                        messages.any { it.status == MessageStatus.GENERATING && it.message == PARTIAL_REPLY }
                    }
                    val stop = compose.onNodeWithContentDescription("Stop Button")
                    compose.waitUntil(TIMEOUT_MS) { stop.isDisplayed() }
                    stop.assertIsEnabled().performClick()
                    val cancelled = awaitSettledMessages(chat, count = 2).last()
                    assertEquals(MessageStatus.CANCELLED, cancelled.status)
                    assertEquals(MessageErrorCode.USER_CANCELLED, cancelled.errorCode)
                    releaseStream.countDown()

                    sendPrompt()
                    assertPromptReceived(backend)
                    val saved = awaitSettledMessages(chat, count = 4)
                    assertSavedTurns(saved)
                    assertReplyDisplayed(saved.lastIndex)
                }
                historyReady = true
            } finally {
                releaseStream.countDown()
                runBlocking {
                    appDatabase.serverProfileDao().deleteHost(title)
                    previousEndpoint?.let { urls.setActive(it.id) }
                    if (!historyReady) deleteChat(chat)
                }
            }
        }
    }

    @Test
    fun reopensHistoryAfterRestart() {
        val chat = runBlocking { database.chatDao().getAllChats().first().single { it.title == title } }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                openChatFromHistory()
                val history = compose.onNodeWithTag("chat-message-list")
                compose.waitUntil(TIMEOUT_MS) {
                    history.isDisplayed() && compose.onAllNodes(hasTestTag("userChatBubble")).fetchSemanticsNodes().isNotEmpty()
                }
                history.performScrollToNode(hasText("Generation cancelled"))
                compose.onNodeWithText("Generation cancelled").assertIsDisplayed()
                val saved = awaitSettledMessages(chat, count = 4)
                assertSavedTurns(saved)
                assertReplyDisplayed(saved.lastIndex)
            }
        } finally {
            runBlocking { deleteChat(chat) }
        }
    }

    private fun openChatFromHistory() {
        val drawer = compose.onNodeWithContentDescription("チャット一覧")
        compose.waitUntil(TIMEOUT_MS) { drawer.isDisplayed() }
        drawer.performClick()
        val chat = compose.onNodeWithText(title)
        compose.waitUntil(TIMEOUT_MS) { chat.isDisplayed() }
        chat.performClick()
    }

    private fun sendPrompt() {
        val input = compose.onNodeWithTag("chat-composer-input")
        compose.waitUntil(TIMEOUT_MS) { input.isDisplayed() }
        input.performTextReplacement(PROMPT)
        val send = compose.onNode(hasTestTag(SEND_CONTROL) and hasContentDescription("Send Button") and isEnabled())
        compose.waitUntil(TIMEOUT_MS) { send.isDisplayed() }
        send.performClick()
    }

    private fun assertPromptReceived(backend: LoopbackBackend) {
        val request = checkNotNull(backend.chatRequests.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            "The chat request did not reach the loopback server"
        }
        assertEquals("/v1/chat/completions", request.path)
        assertTrue(request.body.getBoolean("stream"))
        val messages = request.body.getJSONArray("messages")
        assertEquals(PROMPT, messages.getJSONObject(messages.length() - 1).getString("content"))
    }

    private fun assertReplyDisplayed(index: Int) {
        compose.onNodeWithTag("chat-message-list").performScrollToIndex(index)
        compose.waitForIdle()
        // The Markdown response is rendered with an Android TextView.
        onView(withText(containsString(COMPLETE_REPLY))).check(matches(isViewDisplayed()))
    }

    private fun awaitSettledMessages(chat: Chat, count: Int): List<Message> = awaitMessages(chat) { messages ->
        messages.size >= count && messages.none { it.status in MessageStatus.IN_FLIGHT }
    }

    private fun awaitMessages(chat: Chat, condition: (List<Message>) -> Boolean): List<Message> {
        val rows = database.messageDao().getAllMessages(chat.chatId)
        var messages = emptyList<Message>()
        // Compose must keep advancing frames while its streaming effects write to Room.
        compose.waitUntil(TIMEOUT_MS) {
            messages = runBlocking { rows.first() }
            condition(messages)
        }
        return messages
    }

    private fun assertSavedTurns(messages: List<Message>) {
        assertEquals(listOf(true, false, true, false), messages.map { it.isSendbyMe })
        assertEquals(listOf(PROMPT, PROMPT), messages.filter { it.isSendbyMe }.map { it.message })
        assertEquals(MessageStatus.CANCELLED, messages[1].status)
        assertEquals(MessageErrorCode.USER_CANCELLED, messages[1].errorCode)
        assertEquals(MessageStatus.COMPLETED, messages[3].status)
        assertEquals(COMPLETE_REPLY, messages[3].message)
    }

    private suspend fun deleteChat(chat: Chat) = database.withTransaction {
        val messages = database.messageDao()
        messages.getAllMessages(chat.chatId).first().forEach { messages.deleteMessage(it) }
        database.chatDao().deleteChat(chat)
    }

    private companion object {
        const val TIMEOUT_MS = 30_000L
        const val SEND_CONTROL = "chat-composer-send"
        const val PROMPT = "Smoke test message"
        const val PARTIAL_REPLY = "This reply is still streaming."
        const val COMPLETE_REPLY = "The resend completed successfully."
    }
}
