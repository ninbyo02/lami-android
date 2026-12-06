package io.github.ninbyo02.lami.ui.screens.home

import java.time.OffsetDateTime
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class ScheduledLightingTimeTest {
    private val zone = ZoneId.of("Asia/Tokyo")
    private val now = at("2026-11-29T20:49:00+09:00")
    private fun at(value: String) = OffsetDateTime.parse(value).toInstant().toEpochMilli()
    private fun parse(value: String, time: Long = now) = scheduledLightingTime(value, time, zone)

    @Test fun aBareNineUsesTheNextOccurrenceAtNightAndKanjiAndFullwidthAgree() {
        for (text in listOf("9時に", "９時に", "九時に"))
            assertEquals(text, ScheduledLightingTime.At(at("2026-11-29T21:00:00+09:00")), parse(text))
        assertEquals(ScheduledLightingTime.At(at("2026-11-29T09:00:00+09:00")), parse("9時", at("2026-11-29T08:10:00+09:00")))
        assertEquals(ScheduledLightingTime.At(at("2026-11-30T00:00:00+09:00")), parse("12時"))
    }

    @Test fun explicitClockFormatsAndPeriodsPreserveTheirExactMeaning() {
        for (text in listOf("21:30に", "２１：３０に", "午後9時半に", "夜の9時30分に", "今夜9時半に"))
            assertEquals(text, ScheduledLightingTime.At(at("2026-11-29T21:30:00+09:00")), parse(text))
        for (text in listOf("午前9時に", "09時に", "09:00に"))
            assertEquals(text, ScheduledLightingTime.At(at("2026-11-30T09:00:00+09:00")), parse(text))
        assertEquals(ScheduledLightingTime.At(at("2026-11-30T00:30:00+09:00")), parse("夜12時半に"))
        assertEquals(ScheduledLightingTime.At(at("2026-11-30T00:00:00+09:00")), parse("24時に"))
    }

    @Test fun TodayAndTomorrowDoNotRollAPastExplicitDateToAnotherDay() {
        assertEquals(ScheduledLightingTime.At(at("2026-11-30T07:00:00+09:00")), parse("明日の朝7時に"))
        assertEquals(ScheduledLightingTime.At(at("2026-11-30T21:00:00+09:00")), parse("明日21時に"))
        assertEquals(ScheduledLightingTime.At(at("2026-11-29T21:00:00+09:00")), parse("今日の夜9時に"))
        for (text in listOf("今日9時に", "今日午前9時に", "今朝7時に", "明日今夜9時に"))
            assertTrue(text, parse(text) is ScheduledLightingTime.Invalid)
    }

    @Test fun HoursAndCombinedDurationsRemainRelativeAndBounded() {
        for ((text, minutes) in listOf("1時間後に" to 60, "1時間半後に" to 90, "1時間30分後に" to 90,
            "四十分後に" to 40, "24時間後に" to 1440, "30分後" to 30))
            assertEquals(text, ScheduledLightingTime.Minutes(minutes), parse(text))
        for (text in listOf("0分後に", "25時間後に", "1分1分後に", "30.5分後に", "-1時間後に", "30秒後に"))
            assertTrue(text, parse(text) is ScheduledLightingTime.Invalid)
    }

    @Test fun InvalidTimesAndOverflowNeverBecomeAValidHourOrMinute() {
        for (text in listOf("25時に", "24時1分に", "21時60分に", "4294967305時に", "21時4294967301分に", "-9時に",
            "毎日9時に", "昨日9時に", "明後日9時に", "午後25時に", "9時と10時に"))
            assertTrue(text, parse(text) is ScheduledLightingTime.Invalid)
    }

    @Test fun ExactMinuteBoundariesNeverTriggerAnImmediatePastTime() {
        val target = at("2026-11-29T21:00:00+09:00")
        assertEquals(ScheduledLightingTime.At(target), parse("21時に", target - 1))
        assertTrue(parse("今日21時に", target) is ScheduledLightingTime.Invalid)
        assertEquals(ScheduledLightingTime.At(at("2026-11-30T21:00:00+09:00")), parse("21時に", target))
    }

    @Test fun DstGapsAreRejectedAndTheNextRealOccurrenceIsChosenDuringAnOverlap() {
        val ny = ZoneId.of("America/New_York")
        assertTrue(scheduledLightingTime("今日2:30に", at("2026-03-08T01:00:00-05:00"), ny) is ScheduledLightingTime.Invalid)
        assertEquals(ScheduledLightingTime.At(at("2026-11-01T01:30:00-05:00")),
            scheduledLightingTime("今日1:30に", at("2026-11-01T01:45:00-04:00"), ny))
    }

    @Test fun OtherAmbiguityPoliciesDoNotChangeExplicitTimes() {
        assertEquals(ScheduledLightingTime.At(at("2026-11-30T09:00:00+09:00")),
            scheduledLightingTime("9時に", now, zone, ClockTimeAmbiguity.TWENTY_FOUR_HOUR))
        assertTrue(scheduledLightingTime("9時に", now, zone, ClockTimeAmbiguity.REQUIRE_PERIOD) is ScheduledLightingTime.Invalid)
        assertEquals(ScheduledLightingTime.At(at("2026-11-29T21:00:00+09:00")),
            scheduledLightingTime("午後9時に", now, zone, ClockTimeAmbiguity.REQUIRE_PERIOD))
    }
}
