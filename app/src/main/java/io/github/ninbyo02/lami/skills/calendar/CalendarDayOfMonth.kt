package io.github.ninbyo02.lami.skills.calendar

import java.time.LocalDate
import java.time.YearMonth

internal data class CalendarDayOfMonth(val date: LocalDate, val inferredMonth: Boolean)

/** Creation and reading use the same device-date rule for an omitted month. */
internal fun resolveCalendarDayOfMonth(day: Int, today: LocalDate, text: String): CalendarDayOfMonth {
    require(day in 1..31)
    val monthWords = Regex("再来月|先々月|今月|来月|先月").findAll(text).map { it.value }.distinct().toList()
    require(monthWords.size <= 1) { "月を1つ指定してください。" }
    val month = YearMonth.from(today)
    val specified = monthWords.singleOrNull()?.let { word ->
        month.plusMonths(when (word) { "再来月" -> 2; "来月" -> 1; "先々月" -> -2; "先月" -> -1; else -> 0 })
    }
    val date = specified?.atDay(day) ?: (0L..12L).firstNotNullOfOrNull { offset ->
        month.plusMonths(offset).let { candidate ->
            if (day > candidate.lengthOfMonth()) null else candidate.atDay(day).takeIf { it >= today }
        }
    } ?: throw IllegalArgumentException("日付を確認してください。")
    return CalendarDayOfMonth(date, specified == null)
}
