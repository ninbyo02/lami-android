package io.github.ninbyo02.lami.skills.calendar

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class CalendarTravelScheduleTest {
    private val zone = ZoneId.of("Asia/Tokyo")
    private val clock = Clock.fixed(Instant.parse("2026-12-05T04:39:00Z"), zone)
    private val reported = "8時45分から9時30分まで移動時間を入れてください。19日。"
    private fun draft(prompt: String, clock: Clock = this.clock) = calendarAppointmentDraft(prompt, clock = clock)

    @Test fun theReportedTextCreatesA45MinuteTravelDraftWithoutAskingForAPlace() {
        assertTrue(isCalendarScheduleRequest(reported))
        assertTrue(isCalendarSkillRequest(reported, hasAttachments = false))
        assertNull(calendarReadIntent(reported, clock))
        val result = draft(reported)
        assertEquals("移動時間", result.title)
        assertEquals("2026-12-19", result.startDate)
        assertEquals("2026-12-19", result.endDate)
        assertEquals("08:45", result.startTime)
        assertEquals("09:30", result.endTime)
        assertEquals("", result.location)
        assertEquals("", result.description)
        assertFalse(result.facilityReviewRequired)
        assertTrue(result.notes.any { "2026年12月19日" in it })
        assertEquals(Instant.parse("2026-12-18T23:45:00Z").toEpochMilli(), result.event().startMillis)
        assertEquals(45L, Duration.ofMillis(result.event().endMillis - result.event().startMillis).toMinutes())
    }

    @Test fun dateOrderFullWidthDigitsAndTravelWordingDoNotRequireTheWordCalendar() {
        for (text in listOf(reported, "19日、8:45〜9:30の移動時間を追加して。", "１９日、８時４５分から９時３０分まで移動時間を入れて下さい。",
            "移動の時間を19日8:45から9:30まで確保して。", "19日8:45〜9:30に移動の予定を入れて。",
            "19日8:45〜9:30に移動枠を取って。", "8時45分から9時30分まで移動時間を入れ\nてください。19日。")) {
            assertTrue(text, isCalendarScheduleRequest(text))
            val result = draft(text)
            assertEquals(text, "2026-12-19", result.startDate)
            assertEquals(text, "08:45", result.startTime)
            assertEquals(text, "09:30", result.endTime)
            assertEquals(text, "移動時間", result.title)
        }
    }

    @Test fun durationAndRouteQuestionsNegationsAndPastClaimsDoNotCreateCalendarEvents() {
        for (text in listOf("19日8:45〜9:30の移動時間を教えて。", "移動時間を計算して", "19日の移動時間はどれくらい？",
            "移動時間の追加方法を教えて", "19日に移動時間を入れないで", "19日に移動時間を追加しないで", "移動時間を入れてほしくない",
            "19日の移動時間を変更して", "19日の移動時間を削除して", "19日の移動時間を追加しました", "19日8:45にタクシーを予約して"))
            assertFalse(text, isCalendarScheduleRequest(text))
    }

    @Test fun creationAndReadingResolveTheSameNextDayAcrossYearAndShortMonthBoundaries() {
        for ((instant, day, expected) in listOf(
            Triple("2026-12-05T00:00:00Z", 19, "2026-12-19"),
            Triple("2026-12-20T00:00:00Z", 19, "2027-01-19"),
            Triple("2026-02-05T00:00:00Z", 31, "2026-03-31"),
            Triple("2026-12-19T00:00:00Z", 19, "2026-12-19"),
        )) {
            val now = Clock.fixed(Instant.parse(instant), zone)
            val created = draft("${day}日8:45〜9:30に移動時間を入れて", now)
            val read = (calendarReadIntent("${day}日の予定を教えて", now) as CalendarReadIntent.Query).request
            assertEquals(expected, created.startDate)
            assertEquals(read.start.toString(), created.startDate)
        }
    }

    @Test fun explicitMonthsAndYearsDoNotAcquireASecondConflictingBareDay() {
        for ((prefix, expected) in listOf("1月19日" to "2027-01-19", "2027年1月19日" to "2027-01-19",
            "2027-01-19" to "2027-01-19", "来月19日" to "2027-01-19", "今月19日" to "2026-12-19", "先月19日" to "2026-11-19"))
            assertEquals(prefix, expected, draft("${prefix} 8:45〜9:30に移動時間を入れて").startDate)
    }

    @Test fun dayDurationsAndUnrelatedOcrNumbersAreNotCalendarDates() {
        for (days in listOf("19日間", "19日後", "19日前", "19日分", "19日以内", "19日おき", "119日")) {
            val result = draft("移動時間を8:45〜9:30に入れて。$days")
            assertEquals(days, "", result.startDate)
            invalid(result)
        }
        val result = calendarAppointmentDraft("8:45〜9:30に移動時間を入れて", "受付日:19日", clock)
        assertEquals("", result.startDate)
    }

    @Test fun impossibleConflictingAndRecurringDaysRemainUnsavable() {
        for (text in listOf("0日8:45〜9:30に移動時間を入れて", "32日8:45〜9:30に移動時間を入れて",
            "19日と20日8:45〜9:30に移動時間を入れて", "毎月19日8:45〜9:30に移動時間を入れて")) {
            assertEquals(text, "", draft(text).startDate)
            invalid(draft(text))
        }
        val january = Clock.fixed(Instant.parse("2026-01-20T00:00:00Z"), zone)
        assertEquals("", draft("来月31日8:45〜9:30に移動時間を入れて", january).startDate)
    }

    @Test fun aNamedDestinationDoesNotTurnATravelBlockIntoADoctorAppointment() {
        val result = draft("19日8:45〜9:30に移動時間を入れて\n医療機関名:サンプル眼科クリニック")
        assertEquals("移動時間", result.title)
        assertEquals("サンプル眼科クリニック", result.location)
        assertEquals("移動時間", result.withFacilityName("別の眼科医院").title)
        assertEquals("移動（行き）", draft("19日8:45〜9:30の「移動（行き）」をGoogleカレンダーに登録して").title)
    }

    @Test fun missingOrReversedTimesAreNotRepairedByGuessing() {
        invalid(draft("19日に移動時間を8:45から入れて"))
        invalid(draft("19日に9:30から8:45まで移動時間を入れて"))
    }

    private fun invalid(draft: CalendarAppointmentDraft) {
        try { draft.event(); fail("Uncertain travel details must not be saved") } catch (_: IllegalArgumentException) { }
    }
}
