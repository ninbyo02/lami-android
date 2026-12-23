package io.github.ninbyo02.lami.skills.calendar

import android.net.Uri
import io.github.ninbyo02.lami.tts.SpeechTextBuilder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class CalendarSpeechTest {
    private val query = CalendarQuery(LocalDate.parse("2026-12-19"), LocalDate.parse("2026-12-20"), ZoneId.of("Asia/Tokyo"))
    private val calendar = GoogleCalendar(1, "個人の予定", "private@example.invalid")
    private val entry = CalendarAgendaEntry(1, calendar, "診察", millis("2026-12-19T00:30:00Z"), millis("2026-12-19T01:30:00Z"),
        location = "テスト医院", description = "担当医師: テスト医師\n受付場所: 19階総合受付")

    @Test fun appointmentSpeechHasDateTimePlaceAndReceptionWithoutTechnicalFooterOrAccount() {
        val speech = calendarAgendaSpeech(CalendarAgenda(query, 1, listOf(entry)))
        assertTrue(speech.contains("2026年12月19日、土曜日の予定をお伝えするね。"))
        assertTrue(speech.contains("9時30分から10時30分まで、診察。"))
        assertTrue(speech.contains("場所は、テスト医院だよ。"))
        assertTrue(speech.contains("担当医師は、テスト医師。\n受付場所は、19階の総合受付。"))
        assertFalse(speech.contains("private@example.invalid"))
        assertFalse(speech.contains("Asia/Tokyo"))
        assertFalse(speech.contains("同期されている"))
        val normalized = SpeechTextBuilder.build(speech)
        assertTrue(normalized, normalized.contains("じゅうくにち"))
        assertTrue(normalized, normalized.contains("くじさんじゅっぷん"))
    }

    @Test fun defaultAndTitleOnlySpeechOmitUnapprovedAppointmentFields() {
        val appointment = entry.copy(title = "診察（テスト医院）")
        val agenda = CalendarAgenda(query, 1, listOf(appointment))
        val content = calendarAgendaSpeechContent(agenda)
        assertTrue(content.basic.contains("1件"))
        assertTrue(content.basic.contains("9時30分から10時30分まで、予定"))
        for (field in listOf("診察", "テスト医院", "テスト医師", "19階")) assertFalse(field, content.basic.contains(field))
        assertTrue(content.titles.contains(appointment.title))
        assertFalse(content.titles.contains("場所は"))
        assertFalse(content.titles.contains("テスト医師"))
        assertTrue(content.details.contains("場所は、テスト医院"))
        assertTrue(content.details.contains("テスト医師"))
        assertTrue(calendarAgendaMessage(agenda).contains("担当医師: テスト医師"))
    }

    @Test fun weeklySpeechAnnouncesTheDateOnceBeforeEachDaysAppointments() {
        val appointments = listOf(
            appointment("診察", "2026-12-16T00:00:00Z", "2026-12-16T01:00:00Z"),
            appointment("会議", "2026-12-16T05:00:00Z", "2026-12-16T06:00:00Z"),
            appointment("買い物", "2026-12-17T02:00:00Z", "2026-12-17T03:00:00Z"),
        )
        val speech = calendarAgendaSpeech(CalendarAgenda(week, 1, appointments))
        assertTrue(speech, speech.endsWith(
            "12月16日、9時から10時まで、診察。 14時から15時まで、会議。 12月17日、11時から12時まで、買い物。",
        ))
    }

    @Test fun allDayEventsAndTimedEventsAreGroupedByTheirCalendarDates() {
        val appointments = listOf(
            appointment("通院", "2026-12-16T18:00:00Z", "2026-12-16T19:00:00Z"),
            appointment("休暇", "2026-12-17T00:00:00Z", "2026-12-18T00:00:00Z").copy(allDay = true),
            appointment("送迎", "2026-12-17T02:00:00Z", "2026-12-17T03:00:00Z"),
            appointment("散歩", "2026-12-17T18:00:00Z", "2026-12-17T19:00:00Z"),
        )
        val speech = calendarAgendaSpeech(CalendarAgenda(week.copy(zone = ZoneId.of("America/Los_Angeles")), 1, appointments))
        assertTrue(speech, speech.endsWith(
            "12月16日、10時から11時まで、通院。 18時から19時まで、送迎。 12月17日、終日、休暇。 10時から11時まで、散歩。",
        ))
    }

    @Test fun anOvernightAppointmentStillAnnouncesItsEndDateAfterAnotherAppointment() {
        val appointments = listOf(
            appointment("診察", "2026-12-16T00:00:00Z", "2026-12-16T01:00:00Z"),
            appointment("夜の作業", "2026-12-16T14:00:00Z", "2026-12-16T16:00:00Z"),
        )
        val speech = calendarAgendaSpeech(CalendarAgenda(week, 1, appointments))
        assertTrue(speech, speech.endsWith("12月16日、9時から10時まで、診察。 23時から12月17日1時まで、夜の作業。"))
    }

    @Test fun allDayAndOvernightSpeechDoNotLoseTheirDateBoundaries() {
        val allDay = entry.copy(title = "終日の予定", beginMillis = millis("2026-12-19T00:00:00Z"), endMillis = millis("2026-12-20T00:00:00Z"), allDay = true)
        val overnight = entry.copy(title = "夜の作業", beginMillis = millis("2026-12-18T14:00:00Z"), endMillis = millis("2026-12-18T16:00:00Z"))
        val speech = calendarAgendaSpeech(CalendarAgenda(query, 1, listOf(allDay, overnight)))
        assertTrue(speech.contains("終日、終日の予定。"))
        assertTrue(speech.contains("12月18日23時から12月19日1時まで、夜の作業。"))
    }

    @Test fun multiDayAndNewYearSpeechIncludeTheDatesAndYears() {
        val yearEnd = CalendarQuery(LocalDate.parse("2026-12-31"), LocalDate.parse("2027-01-02"), query.zone)
        val crossing = entry.copy(beginMillis = millis("2026-12-31T14:00:00Z"), endMillis = millis("2026-12-31T16:00:00Z"))
        assertTrue(calendarAgendaSpeech(CalendarAgenda(yearEnd, 1, listOf(crossing)))
            .contains("2026年12月31日23時から2027年1月1日1時まで"))
        val allDays = entry.copy(allDay = true, beginMillis = millis("2026-12-18T00:00:00Z"), endMillis = millis("2026-12-21T00:00:00Z"))
        assertTrue(calendarAgendaSpeech(CalendarAgenda(query, 1, listOf(allDays))).contains("12月18日から12月20日まで、終日"))
    }

    @Test fun emptyMissingAndTruncatedAgendasRemainHonestWhenSpoken() {
        assertTrue(calendarAgendaSpeech(CalendarAgenda(query, 1, emptyList())).contains("予定は見つかりませんでした"))
        val absent = calendarAgendaSpeech(CalendarAgenda(query, 0, emptyList()))
        assertTrue(absent.contains("読み取れるGoogleカレンダーがありません"))
        assertFalse(absent.contains("予定は見つかりませんでした"))
        assertTrue(calendarAgendaSpeech(CalendarAgenda(query, 1, listOf(entry), true)).contains("先頭100件を読み上げました"))
    }

    @Test fun registrationAndDuplicateReceiptsSpeakTheirActualSavedDetails() {
        val event = CalendarEvent(entry.title, entry.beginMillis, entry.endMillis, query.zone.id, entry.location, entry.description)
        val receipt = CalendarSaveReceipt(Uri.parse("content://com.android.calendar/events/1"), calendar, event, false)
        assertTrue(calendarSavedSpeech(receipt).startsWith("グーグルカレンダーに予定を保存したよ。"))
        assertTrue(calendarSavedSpeech(receipt).contains("9時30分から10時30分まで、診察。"))
        assertTrue(calendarSavedSpeech(receipt.copy(alreadyExists = true)).startsWith("同じ予定が既に登録されています。"))
        for (saved in listOf(receipt, receipt.copy(alreadyExists = true))) {
            val content = calendarSavedSpeechContent(saved)
            assertTrue(content.basic.contains("9時30分から10時30分まで、予定"))
            assertFalse(content.basic.contains("診察"))
            assertFalse(content.basic.contains("テスト医院"))
            assertFalse(content.titles.contains("テスト医師"))
            assertTrue(content.details.contains("テスト医師"))
        }
    }

    private val week = CalendarQuery(LocalDate.parse("2026-12-14"), LocalDate.parse("2026-12-21"), query.zone)

    private fun appointment(title: String, start: String, end: String) =
        entry.copy(title = title, beginMillis = millis(start), endMillis = millis(end), location = "", description = "")

    private fun millis(value: String) = Instant.parse(value).toEpochMilli()
}
