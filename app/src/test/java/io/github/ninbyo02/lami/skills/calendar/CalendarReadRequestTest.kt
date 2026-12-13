package io.github.ninbyo02.lami.skills.calendar

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class CalendarReadRequestTest {
    private val zone = ZoneId.of("Asia/Tokyo")
    private val clock = Clock.fixed(Instant.parse("2026-12-04T19:33:00Z"), zone)

    @Test fun bothReportedQuestionsResolveToDecember19AndBypassTheChatModel() {
        for (text in listOf("12月19日の予定を教えて。", "19日の予定を教えて。", "２０２６年１２月１９日の予定を教えて", "2026-12-19のスケジュールを見せて")) {
            assertTrue(text, isCalendarSkillRequest(text, hasAttachments = false))
            val query = query(text)
            assertEquals(LocalDate.of(2026, 12, 19), query.start)
            assertEquals(LocalDate.of(2026, 12, 20), query.endExclusive)
            assertEquals(Instant.parse("2026-12-18T15:00:00Z").toEpochMilli(), query.startMillis)
            assertEquals(Instant.parse("2026-12-19T15:00:00Z").toEpochMilli(), query.endMillis)
        }
        assertTrue(query("19日の予定を教えて").interpretation.orEmpty().contains("2026年12月19日"))
        assertFalse(isCalendarSkillRequest("この画像の予定を教えて", hasAttachments = true))
        assertTrue(isCalendarSkillRequest("カレンダーに予定して下さい", hasAttachments = true))
    }

    @Test fun relativeDaysWeeksAndMonthsUseTheLocalDeviceDate() {
        assertEquals(LocalDate.parse("2026-12-05"), query("今日の予定を教えて").start)
        assertEquals(LocalDate.parse("2026-12-06"), query("明日の予定は？").start)
        assertEquals(LocalDate.parse("2026-12-07"), query("明後日の予定を確認して").start)
        assertEquals(LocalDate.parse("2026-12-04"), query("昨日の予定を見せて").start)
        assertEquals(LocalDate.parse("2026-12-06"), query("Show my calendar tomorrow").start)
        assertEquals(LocalDate.parse("2026-11-30"), query("今週の予定を教えて").start)
        assertEquals(LocalDate.parse("2026-12-07"), query("今週の予定を教えて").endExclusive)
        assertEquals(LocalDate.parse("2026-12-07"), query("来週の予定を教えて").start)
        assertEquals(LocalDate.parse("2027-01-01"), query("来月の予定一覧").start)
        assertEquals(LocalDate.parse("2027-02-01"), query("来月の予定一覧").endExclusive)
        assertEquals(LocalDate.parse("2027-01-19"), query("来月19日の予定を教えて").start)
        assertEquals(LocalDate.parse("2026-12-05"), query("カレンダーの予定を見せて").start)
    }

    @Test fun screenshotQuestionsReadTheWholeRequestedWeekFromTheDeviceClock() {
        val reportedClock = Clock.fixed(Instant.parse("2026-12-10T22:32:00Z"), zone)
        for ((prompt, start) in listOf(
            "今週の予定は?" to "2026-12-07",
            "来週の予定は?" to "2026-12-14",
            "再来週の予定は?" to "2026-12-21",
        )) {
            assertTrue(prompt, isCalendarSkillRequest(prompt, hasAttachments = false))
            val request = query(prompt, reportedClock)
            assertEquals(prompt, LocalDate.parse(start), request.start)
            assertEquals(prompt, request.start.plusWeeks(1), request.endExclusive)
        }
    }

    @Test fun briefAndConversationalQuestionsAlsoReachTheCalendarReader() {
        for (prompt in listOf("今週の予定", "来週のスケジュール", "再来週の予定？", "12月19日の予定",
            "予定を確認", "今週の予定はありますか？", "来週の予定はどうなってる？", "再来週の予定はある？")) {
            assertTrue(prompt, isCalendarSkillRequest(prompt, hasAttachments = false))
            assertTrue(prompt, calendarReadIntent(prompt, clock) is CalendarReadIntent.Query)
        }
        for (prompt in listOf("来週の予定を立てて", "今週のスケジュールを作って", "予定を確認しないで"))
            assertNull(prompt, calendarReadIntent(prompt, clock))
    }

    @Test fun weeksAcrossNewYearAndLongerRelativePeriodsDoNotMatchTheirSuffixes() {
        val sunday = Clock.fixed(Instant.parse("2026-12-27T00:00:00Z"), zone)
        assertEquals(LocalDate.parse("2026-12-21"), query("今週の予定は？", sunday).start)
        assertEquals(LocalDate.parse("2026-12-28"), query("来週の予定は？", sunday).start)
        assertEquals(LocalDate.parse("2027-01-04"), query("再来週の予定は？", sunday).start)
        assertEquals(LocalDate.parse("2026-12-07"), query("先々週の予定を教えて", sunday).start)
        assertEquals(LocalDate.parse("2027-02-01"), query("再来月の予定を教えて", sunday).start)
        assertEquals(LocalDate.parse("2026-10-01"), query("先々月の予定を教えて", sunday).start)
        assertEquals(LocalDate.parse("2027-02-19"), query("再来月19日の予定を教えて", sunday).start)
        assertEquals(LocalDate.parse("2026-10-19"), query("先々月19日の予定を教えて", sunday).start)
        assertTrue(calendarReadIntent("今週と来週の予定を教えて", sunday) is CalendarReadIntent.Invalid)
    }

    @Test fun omittedMonthRollsForwardAndExplicitRangesAndPastDatesStayBounded() {
        val later = Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), zone)
        assertEquals(LocalDate.parse("2027-01-19"), query("19日の予定を教えて", later).start)
        assertEquals(LocalDate.parse("2026-12-19"), query("今月19日の予定を教えて", later).start)
        val range = query("12月19日から12月21日までの予定を教えて")
        assertEquals(LocalDate.parse("2026-12-19"), range.start)
        assertEquals(LocalDate.parse("2026-12-22"), range.endExclusive)
        assertEquals(LocalDate.parse("2025-12-19"), query("2025年12月19日の予定を教えて").start)
        val march = Clock.fixed(Instant.parse("2026-02-05T00:00:00Z"), zone)
        assertEquals(LocalDate.parse("2026-03-31"), query("31日の予定を教えて", march).start)
    }

    @Test fun badDatesAndUnrelatedQuestionsDoNotSilentlyReadTodayOrCreateAnEvent() {
        for (text in listOf("2026年2月30日の予定を教えて", "12月32日の予定を教えて", "12月19日と12月20日の予定を教えて", "12月1日から2027年2月1日までの予定を教えて", "9999年12月19日の予定を教えて"))
            assertTrue(text, calendarReadIntent(text, clock) is CalendarReadIntent.Invalid)
        for (text in listOf("Googleカレンダーの使い方を教えて", "予定の立て方を教えて", "12月19日の天気を教えて", "カレンダーの予定を削除して", "カレンダーに予定して下さい"))
            assertNull(text, calendarReadIntent(text, clock))
    }

    @Test fun daylightSavingDaysUseCalendarBoundariesInsteadOfTwentyFourHours() {
        val east = ZoneId.of("America/New_York")
        val spring = CalendarQuery(LocalDate.parse("2026-03-08"), LocalDate.parse("2026-03-09"), east)
        val fall = CalendarQuery(LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-02"), east)
        assertEquals(23 * 3_600_000L, spring.endMillis - spring.startMillis)
        assertEquals(25 * 3_600_000L, fall.endMillis - fall.startMillis)
        assertEquals(24 * 3_600_000L, spring.allDayEndMillis - spring.allDayStartMillis)
    }

    private fun query(text: String, clock: Clock = this.clock) = (calendarReadIntent(text, clock) as CalendarReadIntent.Query).request
}
