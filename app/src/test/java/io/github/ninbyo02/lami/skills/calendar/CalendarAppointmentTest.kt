package io.github.ninbyo02.lami.skills.calendar

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class CalendarAppointmentTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-04T12:00:00Z"), ZoneId.of("Asia/Tokyo"))
    private val reservation = """
        来院日：2026年12月19日(土)
        来院時間：09:30〜10:30
        診察担当医師：テスト医師
        受付場所：１９階総合受付
        医療機関名：サンプル眼科クリニック
    """.trimIndent()

    @Test fun screenshotDetailsProduceARealTokyoIntervalAndKeepReceptionAndDoctor() {
        val draft = calendarAppointmentDraft("予約したのでスケジュールして下さい。", reservation, clock)
        assertEquals("2026-12-19", draft.startDate)
        assertEquals("2026-12-19", draft.endDate)
        assertEquals("09:30", draft.startTime)
        assertEquals("10:30", draft.endTime)
        assertEquals("診察（サンプル眼科クリニック）", draft.title)
        assertEquals("サンプル眼科クリニック", draft.location)
        assertEquals("担当医師: テスト医師\n受付場所: 19階総合受付", draft.description)
        assertEquals(Instant.parse("2026-12-19T00:30:00Z").toEpochMilli(), draft.event().startMillis)
        assertEquals(Instant.parse("2026-12-19T01:30:00Z").toEpochMilli(), draft.event().endMillis)
        assertTrue(draft.notes.isEmpty())
    }

    @Test fun repeatedAppointmentInAChatScreenshotIsOneCandidateAndStatusBarTimesAreIgnored() {
        val screenshot = "21:51\n$reservation\n21:49\nこの予約内容をスケジュールに登録しました。\n日時:2026年12月19日(土)\n診察時間:09:30 ~ 10:30"
        val draft = calendarAppointmentDraft("Googleカレンダーに追加して", screenshot, clock)
        assertEquals("09:30", draft.startTime)
        assertEquals("10:30", draft.endTime)
        assertEquals("2026-12-19", draft.startDate)
        assertTrue(draft.notes.isEmpty())
    }

    @Test fun ocrBulletVariantsDoNotBecomePartOfTheClinicNameOrMistakeReceptionForTheLocation() {
        for (bullet in listOf("·", "∙", "•", "●", "-", "・", "◆")) {
            val draft = calendarAppointmentDraft("カレンダーに追加して", reservation.replace("医療機関名", "${bullet}医療機関名"), clock)
            assertEquals(bullet, "サンプル眼科クリニック", draft.location)
            assertEquals(bullet, "診察（サンプル眼科クリニック）", draft.title)
            assertTrue(draft.description.contains("受付場所: 19階総合受付"))
        }
    }

    @Test fun uncertainAndMissingValuesStayBlankAndCannotBeSaved() {
        val missingEnd = calendarAppointmentDraft("2026/12/19 09:30 診察をGoogleカレンダーに登録して", clock = clock)
        assertEquals("09:30", missingEnd.startTime)
        assertEquals("", missingEnd.endTime)
        invalid(missingEnd)
        val conflicting = calendarAppointmentDraft("カレンダーに追加して", "$reservation\n別の予約:2026年12月20日 13:00〜14:00", clock)
        assertEquals("", conflicting.startDate)
        assertEquals("", conflicting.startTime)
        invalid(conflicting)
        val invalidDate = calendarAppointmentDraft("2026-02-30 09:30〜10:30をカレンダーに登録して", clock = clock)
        assertEquals("", invalidDate.startDate)
        invalid(invalidDate)
        invalid(calendarAppointmentDraft("この予約をカレンダーに登録して", "日時の印刷がかすれています", clock))
        assertEquals("", calendarAppointmentDraft("2026-12-19 25:00〜26:00をカレンダーに登録して", clock = clock).startTime)
    }

    @Test fun malformedTimesStayBlankEvenWhenAValidTimeAlsoAppears() {
        for (time in listOf("123:45", "１３：００９", "123時45分", "午後1時 009分", "13:009 または 13:00")) {
            val draft = calendarAppointmentDraft("2026-12-19 $time をカレンダーに登録して", clock = clock)
            assertEquals(time, "", draft.startTime)
            assertEquals(time, "", draft.endTime)
            assertTrue(time, draft.notes.any { it.contains("開始・終了時刻を確認して入力") })
            invalid(draft)
        }
    }

    @Test fun malformedRangeEndpointsRequireBothTimesToBeEntered() {
        for (range in listOf("123:45〜23:59", "12:00〜13:009", "12:00〜13:9", "123時45分から23時59分", "12時から13時 009分")) {
            val draft = calendarAppointmentDraft("カレンダーに追加して", "日時: 2026-12-19 $range", clock)
            assertEquals(range, "", draft.startTime)
            assertEquals(range, "", draft.endTime)
            assertTrue(range, draft.notes.any { it.contains("開始・終了時刻を確認して入力") })
            invalid(draft)
        }
    }

    @Test fun fullWidthDatesSpokenTimesRelativeDatesAndYearRolloverUseTheDeviceClock() {
        val draft = calendarAppointmentDraft("明日午後１時３０分から午後２時３０分の「面談」を予定に入れて", clock = clock)
        assertEquals("2026-12-05", draft.startDate)
        assertEquals("13:30", draft.startTime)
        assertEquals("14:30", draft.endTime)
        assertEquals("面談", draft.title)
        val nextYear = calendarAppointmentDraft("1月3日9時半〜10時半をカレンダーに登録して", clock = clock)
        assertEquals("2027-01-03", nextYear.startDate)
        assertEquals("09:30", nextYear.startTime)
        assertTrue(nextYear.notes.any { "2027年" in it })
        val fullWidth = calendarAppointmentDraft("２０２６年１２月１９日 ０９：３０－１０：３０をカレンダーに追加して", clock = clock)
        assertEquals("2026-12-19", fullWidth.startDate)
        assertEquals("10:30", fullWidth.endTime)
    }

    @Test fun invalidAndAmbiguousLocalTimesAreNeverSilentlyAdjusted() {
        val draft = CalendarAppointmentDraft("面談", "2026-12-19", "09:30", "2026-12-19", "10:30", "Asia/Tokyo")
        invalid(draft.copy(endTime = "09:00"))
        invalid(draft.copy(startDate = "2026-02-29"))
        invalid(draft.copy(timeZone = "Mars/Olympus"))
        invalid(draft.copy(title = " "))
        invalid(draft.copy(startTime = "24:01"))
        invalid(draft.copy(startDate = "2026-03-08", endDate = "2026-03-08", startTime = "02:30", endTime = "03:30", timeZone = "America/New_York"))
        invalid(draft.copy(startDate = "2026-11-01", endDate = "2026-11-01", startTime = "01:30", endTime = "02:30", timeZone = "America/New_York"))
        assertTrue(draft.copy(startTime = "23:30", endDate = "2026-12-20", endTime = "00:30").event().endMillis > draft.event().endMillis)
    }

    @Test fun onlyCalendarCreationCommandsRouteToTheSkill() {
        listOf("予約したのでスケジュールして下さい。", "この予約内容をスケジュールに登録して下さい", "明日9時から10時に会議をGoogleカレンダーに登録して",
            "カレンダーに追加して", "Googleカレンダーに予約して", "この予定を予定に入れて", "Add this appointment to Google Calendar").forEach { assertTrue(it, isCalendarScheduleRequest(it)) }
        listOf("カレンダーへの登録方法を教えて", "Googleカレンダーとは", "病院の予約をして", "この予約を要約して", "カレンダーに登録しないで",
            "カレンダーの予定を削除して", "予約をキャンセルして", "この予約内容をスケジュールに登録しました。", "40分測って", "照明を予約して").forEach { assertFalse(it, isCalendarScheduleRequest(it)) }
    }

    @Test fun theReportedScheduleWordingAndItsPoliteVariantsOpenCalendarRegistration() {
        for (request in listOf("カレンダーに予定して下さい。", "カレンダーに予定してください。", "Googleカレンダーへ予定して", "この予約をカレンダーに予定しておいてください",
            "カレンダーに予定を設定して", "カレンダーに予定をお願いします")) {
            assertTrue(request, isCalendarScheduleRequest(request))
            val draft = calendarAppointmentDraft(request, reservation, clock)
            assertEquals("2026-12-19", draft.startDate)
            assertEquals("09:30", draft.startTime)
            assertEquals("10:30", draft.endTime)
        }
        for (request in listOf("カレンダーに予定しないで", "カレンダーに予定する方法を教えて", "カレンダーの予定を要約して", "病院の診察を予約して"))
            assertFalse(request, isCalendarScheduleRequest(request))
    }

    private fun invalid(draft: CalendarAppointmentDraft) {
        try { draft.event(); fail("Uncertain appointment must not be accepted: $draft") }
        catch (_: IllegalArgumentException) { }
    }
}
