package io.github.ninbyo02.lami.ui.screens.task

import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.task.AgentTask
import io.github.ninbyo02.lami.task.StepOutcome
import io.github.ninbyo02.lami.task.TaskCapability
import io.github.ninbyo02.lami.task.TaskClock
import io.github.ninbyo02.lami.task.TaskPlan
import io.github.ninbyo02.lami.task.TaskRepository
import io.github.ninbyo02.lami.task.hashFields
import io.github.ninbyo02.lami.task.newTaskId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskHistoryInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun opensCompletedHistoryFromTheDrawerAndDeletesTheSelectedResult() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("taskHistorySandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val database = ChatDatabase.getDatabase(context)
        val olderOrigin = newTaskId()
        val chat = runBlocking {
            val seed = Chat(title = "完了履歴の検証 ${System.nanoTime()}")
            seed.copy(chatId = database.chatDao().insertChat(seed).toInt())
        }
        try {
            val now = System.currentTimeMillis()
            val (old, recent) = runBlocking {
                database.messageDao().insertMessageAndReturnId(Message(chatId = chat.chatId, message = "テスト依頼", isSendbyMe = true))
                complete(database, chat.chatId, olderOrigin, now - 8 * 24 * 60 * 60 * 1_000L, "過去の確認結果") to
                    complete(database, chat.chatId, newTaskId(), now, "直近の確認結果")
            }
            val drawer = compose.onNodeWithContentDescription("チャット一覧")
            compose.waitUntil(15_000) { drawer.isDisplayed() }
            drawer.performClick()
            compose.onNodeWithText(context.getString(R.string.task_center_title)).performClick()

            val recentCard = compose.onNodeWithTag("task_card_${recent.id}")
            val oldCardTag = "task_card_${old.id}"
            val oldCard = compose.onNodeWithTag(oldCardTag)
            compose.waitUntil(15_000) { recentCard.isDisplayed() }
            compose.onNodeWithTag("task_list_tab").assertIsSelected()
            oldCard.assertDoesNotExist()
            val history = compose.onNodeWithTag("task_history_tab")
            history.performClick()
            compose.waitUntil(15_000) { oldCard.isDisplayed() }
            history.assertIsSelected()
            recentCard.assertDoesNotExist()
            compose.onNode(hasText("詳細") and hasAnyAncestor(hasTestTag(oldCardTag))).performClick()
            val delete = compose.onNodeWithTag("task_delete")
            compose.waitUntil(15_000) { delete.isDisplayed() }
            compose.onNodeWithText("${old.title} を保存しました。").assertIsDisplayed()
            delete.performClick()

            val option = compose.onNodeWithTag("task_delete_chat_result")
            option.assertIsOff().performClick()
            compose.onNodeWithTag("task_delete_confirm").performClick()
            compose.waitUntil(15_000) { history.isDisplayed() && !oldCard.isDisplayed() }
            history.assertIsSelected()
            oldCard.assertDoesNotExist()
            runBlocking {
                assertNull(database.taskDao().task(old.id))
                val rows = database.messageDao().getAllMessages(chat.chatId).first()
                assertEquals(listOf("テスト依頼"), rows.filter { it.isSendbyMe }.map { it.message })
                assertEquals(listOf(recent.finalMessageId), rows.filterNot { it.isSendbyMe }.map { it.messageID })
            }
        } finally {
            runBlocking {
                val sqlite = database.openHelper.writableDatabase
                sqlite.execSQL("DELETE FROM agent_task WHERE chatId = ?", arrayOf(chat.chatId))
                sqlite.execSQL("DELETE FROM task_event WHERE id = ?", arrayOf(hashFields("deleted-task-origin-v1", olderOrigin)))
                database.chatDao().deleteChat(chat)
            }
        }
    }

    private suspend fun complete(database: ChatDatabase, chatId: Int, origin: String, at: Long, title: String): AgentTask {
        val clock = object : TaskClock {
            override fun epochMs() = at
            override fun elapsedMs() = 0L
        }
        val repository = TaskRepository(database, clock, newTaskId())
        val plan = TaskPlan(title, listOf(TaskCapability.RUNTIME_STATUS))
        val id = repository.create(origin, chatId, plan).taskId
        val claim = requireNotNull(repository.claimNext(id, runVersion = 1) { true })
        requireNotNull(repository.markDispatched(claim) { true })
        assertTrue(repository.finish(claim, StepOutcome.Success("$title を保存しました。")))
        repository.publishFinal(id)
        return requireNotNull(database.taskDao().task(id))
    }
}
