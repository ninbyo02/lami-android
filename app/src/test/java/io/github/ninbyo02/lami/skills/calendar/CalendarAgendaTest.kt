package io.github.ninbyo02.lami.skills.calendar

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class CalendarAgendaTest {
    private val query = CalendarQuery(LocalDate.parse("2026-12-19"), LocalDate.parse("2026-12-20"), ZoneId.of("Asia/Tokyo"))
    private val calendar = GoogleCalendar(1, "自分の予定", "user@example.invalid")
    private fun millis(text: String) = Instant.parse(text).toEpochMilli()

    @Test fun theSavedAppointmentShowsItsActualTimePlaceAndReception() {
        val event = CalendarAgendaEntry(1, calendar, "診察", millis("2026-12-19T00:30:00Z"), millis("2026-12-19T01:30:00Z"),
            location = "テスト医院", description = "受付場所: 19階総合受付")
        val text = calendarAgendaMessage(CalendarAgenda(query, 1, listOf(event)))
        assertTrue(text.contains("2026年12月19日（土）"))
        assertTrue(text.contains("09:30〜10:30　診察"))
        assertTrue(text.contains("テスト医院"))
        assertTrue(text.contains("受付場所: 19階総合受付"))
        assertFalse(text.contains("アクセスする権限がありません"))
    }

    @Test fun allDayAndOvernightEventsRespectTheirDifferentDateBoundaries() {
        val previousAllDay = CalendarAgendaEntry(1, calendar, "前日の終日予定", millis("2026-12-18T00:00:00Z"), millis("2026-12-19T00:00:00Z"), true)
        val actualAllDay = previousAllDay.copy(eventId = 2, title = "終日の予定", beginMillis = millis("2026-12-19T00:00:00Z"), endMillis = millis("2026-12-20T00:00:00Z"))
        val overnight = previousAllDay.copy(eventId = 3, title = "夜の作業", beginMillis = millis("2026-12-18T14:00:00Z"), endMillis = millis("2026-12-18T16:00:00Z"), allDay = false)
        assertFalse(previousAllDay.overlaps(query))
        assertTrue(actualAllDay.overlaps(query))
        assertTrue(overnight.overlaps(query))
        assertTrue(calendarAgendaMessage(CalendarAgenda(query, 1, listOf(actualAllDay, overnight))).contains("終日　終日の予定"))
        val next = actualAllDay.copy(beginMillis = query.endMillis, endMillis = query.endMillis + 1000, allDay = false)
        assertFalse(next.overlaps(query))
    }

    @Test fun emptyResultsMissingCalendarsAndTruncatedResultsAreDistinct() {
        val empty = calendarAgendaMessage(CalendarAgenda(query, 1, emptyList()))
        val absent = calendarAgendaMessage(CalendarAgenda(query, 0, emptyList()))
        assertTrue(empty.contains("予定は見つかりませんでした"))
        assertTrue(absent.contains("読み取れるGoogleカレンダーがありません"))
        assertFalse(absent.contains("予定は見つかりませんでした"))
        assertTrue(calendarAgendaMessage(CalendarAgenda(query, 1, emptyList(), true)).contains("先頭100件"))
    }

    @Test fun weeklyAllDayEventsShowWhichDateTheyBelongTo() {
        val week = CalendarQuery(LocalDate.parse("2026-12-14"), LocalDate.parse("2026-12-21"), query.zone)
        val entry = CalendarAgendaEntry(1, calendar, "休暇", millis("2026-12-19T00:00:00Z"), millis("2026-12-20T00:00:00Z"), true)
        val text = calendarAgendaMessage(CalendarAgenda(week, 1, listOf(entry)))
        assertTrue(text, text.contains("12/19（土） 終日　休暇"))
    }
}
