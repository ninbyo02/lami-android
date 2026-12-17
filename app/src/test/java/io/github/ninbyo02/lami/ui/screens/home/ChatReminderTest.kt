package io.github.ninbyo02.lami.ui.screens.home

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class ChatReminderTest {
    private val zone = ZoneId.of("Asia/Tokyo")
    private fun epoch(value: String) = LocalDateTime.parse(value).atZone(zone).toInstant().toEpochMilli()
    private val now = epoch("2026-12-17T21:08")

    @Test fun reportedStatementBecomesADatedReminder() {
        val expected = ChatTimerRequest.Reminder(epoch("2026-12-18T08:00"), "会社に向かう")
        assertEquals(expected, chatReminderRequest("明日の8時に会社に向かう予定です", now, zone))
        assertEquals(expected, chatReminderRequest("明日の朝8時に会社に向かうことをリマインドして", now, zone))
        assertEquals(epoch("2026-12-18T08:00"),
            (chatReminderRequest("明日の朝8時に知らせて", now, zone) as ChatTimerRequest.Reminder).deadlineEpochMs)
        assertTrue(chatTimerRequest("明日の８時に会社に向かう予定です。", nowMs = now) is ChatTimerRequest.Reminder)
        assertEquals(ChatTimerRequest.Start(600000), chatTimerRequest("10分後に知らせて"))
    }

    @Test fun handlesDatesBeyond24HoursAndMinutePrecision() {
        val expected = ChatTimerRequest.Reminder(epoch("2026-12-19T20:30"), "買い物")
        for (text in listOf("明後日の午後8時半に買い物を通知して", "12月19日20:30に買い物を知らせて",
                "2026年12月19日の20時30分に買い物をリマインドして"))
            assertEquals(text, expected, chatReminderRequest(text, now, zone))
    }

    @Test fun pastInvalidAndAmbiguousRequestsCannotRegister() {
        for (text in listOf("今日の8時に通知して", "明日25時に知らせて", "明日8:70に通知して", "2月30日8時に通知して",
            "明日8時に出発して9時に到着する予定です", "明日にリマインドして"))
            assertTrue(text, chatReminderRequest(text, now, zone) is ChatTimerRequest.Invalid)
        for (text in listOf("明日の8時に出発する予定ですか", "明日の8時に出発する予定です？", "明日の8時に通知しないで",
            "「明日の8時に通知して」を翻訳して", "明日の8時に照明を消して", "明日の8時に会議をカレンダーに登録して"))
            assertFalse(text, chatTimerRequest(text, nowMs = now) is ChatTimerRequest.Reminder)
    }
}
