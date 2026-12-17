package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.isCalendarReadHistory
import io.github.ninbyo02.lami.skills.calendar.AndroidGoogleCalendarStore
import io.github.ninbyo02.lami.skills.calendar.CalendarAppointmentDraft
import io.github.ninbyo02.lami.skills.calendar.CalendarReadIntent
import io.github.ninbyo02.lami.skills.calendar.calendarReadIntent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Uses an opted-in emulator and a disposable, unsynced test account. */
@RunWith(AndroidJUnit4::class)
class CalendarReadTaskInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun composerReadsTheWeekThroughTaskCenterAndReturnsToTheChat() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("calendarProviderSandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        for (permission in listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
        }
        val database = ChatDatabase.getDatabase(context)
        val sandbox = runBlocking { CalendarProviderTestSandbox.create(context) }
        val chat = runBlocking {
            val seed = Chat(title = "週次タスク検証 ${System.nanoTime()}")
            seed.copy(chatId = database.chatDao().insertChat(seed).toInt())
        }
        try {
            val prompt = "今週の予定を確認"
            val week = (calendarReadIntent(prompt) as CalendarReadIntent.Query).request
            val date = week.start.plusDays(1).toString()
            val eventTitle = "タスクで確認するテスト予定"
            runBlocking {
                AndroidGoogleCalendarStore(context) { _, _, _ -> }.save(sandbox.id, CalendarAppointmentDraft(
                    eventTitle, date, "09:30", date, "10:00", week.zone.id, "", "",
                ).event())
            }

            val list = compose.onNodeWithContentDescription("チャット一覧")
            compose.waitUntil(15_000) { list.isDisplayed() }
            list.performClick()
            val chatEntry = compose.onNodeWithText(chat.title)
            compose.waitUntil(15_000) { chatEntry.isDisplayed() }
            chatEntry.performClick()
            compose.onNodeWithTag("chat-composer-input").performTextReplacement(prompt)
            compose.onNodeWithTag("chat-composer-send").assertIsEnabled().performClick()
            compose.waitUntil(15_000) { compose.onNodeWithTag("task_center").isDisplayed() }
            val result = compose.onNodeWithText(eventTitle, substring = true)
            compose.waitUntil(15_000) { result.isDisplayed() }
            result.assertIsDisplayed()
            compose.onNodeWithContentDescription("戻る").performClick()
            val history = compose.onNodeWithTag("calendar-read-history-card")
            compose.waitUntil(15_000) { history.isDisplayed() }
            compose.onNodeWithTag("calendar-read-history-details").performClick()
            result.assertIsDisplayed()

            val rows = runBlocking { database.messageDao().getAllMessages(chat.chatId).first() }
            assertEquals(2, rows.size)
            assertEquals(prompt, rows.first().message)
            assertTrue(rows.last().isCalendarReadHistory())
            assertTrue(eventTitle !in rows.last().message)
        } finally {
            runBlocking {
                database.openHelper.writableDatabase.execSQL("DELETE FROM agent_task WHERE chatId = ?", arrayOf(chat.chatId))
                database.chatDao().deleteChat(chat)
            }
            sandbox.close()
        }
    }
}
