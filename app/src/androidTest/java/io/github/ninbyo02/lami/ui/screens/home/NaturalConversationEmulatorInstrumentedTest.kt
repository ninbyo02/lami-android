package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.util.Log
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.entity.ServerHost
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in exercise with a real inference endpoint on a dedicated emulator, never a phone. */
@RunWith(AndroidJUnit4::class)
class NaturalConversationEmulatorInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val database get() = ChatDatabase.getDatabase(context)

    @Test fun realConversation() {
        val args = InstrumentationRegistry.getArguments()
        val runId = args.getString("ncRun")
        assumeTrue("Opt-in natural conversation evaluation", !runId.isNullOrBlank())
        check(context.packageName.endsWith(".emulatorsmoke"))
        val host = "natural-conversation-$runId"
        val origin = "http://10.0.2.2:" + (args.getString("ncPort") ?: "18652")
        val appDb = AppDatabase.getDatabase(context)
        val urls = appDb.baseUrlDao()
        val previous = runBlocking { urls.getActive() }
        val groups = listOf(
            listOf("おはよう", "今日は寒いね", "ありがとう", "おやすみ"),
            listOf("ただいま", "今日は仕事で疲れた", "明日はゆっくりしたい", "ありがとう"),
            listOf("ちょっと相談していい？", "電験三種の数学を勉強したい。最初は何から始めたらいい？",
                "二次方程式 2x²-8=0 を解いて、途中式も説明して", "ありがとう"),
        )
        try {
            runBlocking {
                val settings = SettingsPreferences(context)
                settings.saveInferenceTarget(InferenceTarget.SERVER)
                settings.setTtsEnabled(false)
                settings.saveCodexEnabled(false)
                appDb.serverProfileDao().saveHost(ServerHost(host, host, "10.0.2.2", "off"))
                val endpoint = urls.insert(BaseUrl(url = origin, hostId = host,
                    provider = RemoteProvider.OPENAI_COMPATIBLE.storageValue)).toInt()
                urls.setActive(endpoint)
            }
            groups.forEachIndexed { group, prompts ->
                val title = "$host-$group"
                val chat = runBlocking { Chat(title = title).let { it.copy(chatId = database.chatDao().insertChat(it).toInt()) } }
                try {
                    ActivityScenario.launch(MainActivity::class.java).use {
                        val drawer = compose.onNodeWithContentDescription("チャット一覧")
                        compose.waitUntil(60_000) { drawer.isDisplayed() }
                        drawer.performClick()
                        val item = compose.onNodeWithText(title)
                        compose.waitUntil(60_000) { item.isDisplayed() }
                        item.performClick()
                        prompts.forEachIndexed { index, prompt ->
                            val input = compose.onNodeWithTag("chat-composer-input")
                            compose.waitUntil(60_000) { input.isDisplayed() }
                            input.performTextReplacement(prompt)
                            val send = compose.onNode(hasTestTag("chat-composer-send") and hasContentDescription("Send Button") and isEnabled())
                            compose.waitUntil(60_000) { send.isDisplayed() }
                            send.performClick()
                            var rows = emptyList<Message>()
                            compose.waitUntil(120_000) {
                                rows = runBlocking { database.messageDao().getAllMessages(chat.chatId).first() }
                                rows.size >= (index + 1) * 2 && rows.none { it.status in MessageStatus.IN_FLIGHT }
                            }
                            val reply = rows.last()
                            assertEquals(MessageStatus.COMPLETED, reply.status)
                            assertTrue(reply.message.isNotBlank())
                            assertEquals(prompt, rows[rows.lastIndex - 1].message)
                            Log.i("LamiNaturalEval", "run=$runId group=$group case=$index user=$prompt reply=${reply.message.replace("\n", "\\n")}")
                        }
                    }
                } finally {
                    runBlocking {
                        database.withTransaction {
                            val messages = database.messageDao()
                            messages.getAllMessages(chat.chatId).first().forEach { messages.deleteMessage(it) }
                            database.chatDao().deleteChat(chat)
                        }
                    }
                }
            }
        } finally {
            runBlocking {
                appDb.serverProfileDao().deleteHost(host)
                previous?.let { urls.setActive(it.id) }
            }
        }
    }
}
