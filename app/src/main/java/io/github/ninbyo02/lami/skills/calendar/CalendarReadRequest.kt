package io.github.ninbyo02.lami.skills.calendar

import io.github.ninbyo02.lami.laya.LayaIntentResolver
import java.text.Normalizer
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

internal data class CalendarQuery(
    val start: LocalDate,
    val endExclusive: LocalDate,
    val zone: ZoneId,
    val interpretation: String? = null,
) {
    init {
        require(ChronoUnit.DAYS.between(start, endExclusive) in 1..31) { "予定を確認する期間は1〜31日で指定してください。" }
        require(start.year in 1900..2200 && endExclusive.year in 1900..2201) { "日付を確認してください。" }
    }
    val startMillis: Long get() = start.atStartOfDay(zone).toInstant().toEpochMilli()
    val endMillis: Long get() = endExclusive.atStartOfDay(zone).toInstant().toEpochMilli()
    // Android stores all-day dates at UTC midnight, independently of the display time zone.
    val allDayStartMillis: Long get() = start.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    val allDayEndMillis: Long get() = endExclusive.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}

internal sealed interface CalendarReadIntent {
    data class Query(val request: CalendarQuery) : CalendarReadIntent
    data class Invalid(val message: String) : CalendarReadIntent
}

internal fun isCalendarSkillRequest(prompt: String, hasAttachments: Boolean): Boolean =
    isCalendarScheduleRequest(prompt) || !hasAttachments && isCalendarReadRequest(prompt)

internal fun isCalendarReadRequest(prompt: String): Boolean {
    if (prompt.length !in 1..12_000 || isCalendarScheduleRequest(prompt)) return false
    if (LayaIntentResolver.compoundReadOrder(prompt) != null) return true
    val text = Normalizer.normalize(LayaIntentResolver.calendarReadText(prompt), Normalizer.Form.NFKC).trim()
    if (Regex("削除|取り消|キャンセル|変更して|使い方|方法|仕組み|立て方|とは|確認しないで|見せないで|教えないで|読まないで|読み上げないで").containsMatchIn(text)) return false
    return Regex("予定|スケジュール|カレンダー|(?i)\\bcalendar\\b").containsMatchIn(text) &&
        (calendarBriefReadRequest.matches(text) ||
            Regex("教えて|おしえて|見せて|みせて|確認|見たい|調べて|読み上げて|読んで|一覧|何がある|なにがある|入ってる|入っています|入っている|どうなって|ありますか|ある(?:かな|[?？])|予定は[?？。\\s]*$|(?i)\\b(?:show|list|what)\\b").containsMatchIn(text))
}

private val calendarRelativeWeek = Regex("再来週|先々週|今週|来週|先週")
private val calendarRelativeMonth = Regex("再来月|先々月|今月|来月|先月")
private val calendarBriefReadRequest = Regex(
    "(?:(?:今日|きょう|明日|あした|明後日|あさって|昨日|きのう|再来週|先々週|今週|来週|先週|再来月|先々月|今月|来月|先月|[0-9年月日/.-]+)の?)?" +
        "(?:(?:私|自分)の)?(?:予定|スケジュール|(?:Google|グーグル)?カレンダー)(?:一覧|は)?[?？。!！\\s]*",
    RegexOption.IGNORE_CASE,
)

/** Resolve dates from the device clock; an omitted month means the next occurrence of that day. */
internal fun calendarReadIntent(prompt: String, clock: Clock = Clock.systemDefaultZone()): CalendarReadIntent? {
    if (LayaIntentResolver.unsupportedCompoundRead(prompt))
        return CalendarReadIntent.Invalid("複合依頼の全操作を確認できません。予定・推論状態を別々の明示指示で確認してください。予定はまだ読み取っていません。")
    if (!isCalendarReadRequest(prompt)) return null
    val normalized = Normalizer.normalize(
        if (LayaIntentResolver.compoundReadOrder(prompt) != null) "今週の予定を確認して"
        else LayaIntentResolver.calendarReadText(prompt), Normalizer.Form.NFKC,
    )
    val text = normalized.replace(Regex("\\s+"), "")
    val today = LocalDate.now(clock)
    val dates = mutableListOf<Pair<Int, LocalDate>>()
    val matched = mutableListOf<IntRange>()
    var interpretation: String? = null
    fun result(start: LocalDate, end: LocalDate = start.plusDays(1)): CalendarReadIntent =
        CalendarReadIntent.Query(CalendarQuery(start, end, clock.zone, interpretation))
    return try {
        for (pattern in listOf(Regex("(?<![0-9])([0-9]{4})年([0-9]{1,2})月([0-9]{1,2})日"),
            Regex("(?<![0-9])([0-9]{4})[-/.]([0-9]{1,2})[-/.]([0-9]{1,2})(?![0-9])"))) {
            pattern.findAll(text).forEach {
                matched += it.range
                dates += it.range.first to LocalDate.of(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt())
            }
        }
        for (pattern in listOf(Regex("(?<![0-9])([0-9]{1,2})月([0-9]{1,2})日"), Regex("(?<![0-9/])([0-9]{1,2})/([0-9]{1,2})(?![0-9/])"))) {
            pattern.findAll(text).filter { m -> matched.none { m.range.first in it } }.forEach {
                matched += it.range
                val month = it.groupValues[1].toInt()
                val day = it.groupValues[2].toInt()
                dates += it.range.first to LocalDate.of(today.year, month, day).let { date -> if (date < today) date.plusYears(1) else date }
            }
        }
        Regex("(?<![0-9])([0-9]{1,2})日").findAll(text).filter { m -> matched.none { m.range.first in it } }.forEach {
            val resolved = resolveCalendarDayOfMonth(it.groupValues[1].toInt(), today, text)
            val date = resolved.date
            interpretation = "月の指定がないため、${date.year}年${date.monthValue}月${date.dayOfMonth}日を確認しました。".takeIf { resolved.inferredMonth }
            dates += it.range.first to date
        }
        Regex("明後日|あさって|明日|あした|今日|きょう|昨日|きのう|(?i)\\b(?:today|tomorrow|yesterday)\\b").findAll(normalized).forEach {
            dates += it.range.first to today.plusDays(when (it.value.lowercase()) {
                "明後日", "あさって" -> 2; "明日", "あした", "tomorrow" -> 1; "昨日", "きのう", "yesterday" -> -1; else -> 0
            })
        }
        val unique = dates.sortedBy { it.first }.map { it.second }.distinct()
        if (unique.size == 1) return result(unique.single())
        if (unique.size == 2 && Regex("から|まで|[〜～~]").containsMatchIn(text)) return result(unique[0], unique[1].plusDays(1))
        if (unique.size > 1) return CalendarReadIntent.Invalid("確認する日付を1つ、または開始日から終了日までの期間で指定してください。予定はまだ読み取っていません。")
        val weeks = calendarRelativeWeek.findAll(text).map { it.value }.distinct().toList()
        val months = calendarRelativeMonth.findAll(text).map { it.value }.distinct().toList()
        if (weeks.size + months.size > 1) return CalendarReadIntent.Invalid("確認する期間を1つ、または開始日から終了日までで指定してください。予定はまだ読み取っていません。")
        weeks.singleOrNull()?.let {
            val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                .plusWeeks(when (it) { "再来週" -> 2; "来週" -> 1; "先々週" -> -2; "先週" -> -1; else -> 0 })
            return result(monday, monday.plusWeeks(1))
        }
        months.singleOrNull()?.let {
            val month = YearMonth.from(today).plusMonths(when (it) { "再来月" -> 2; "来月" -> 1; "先々月" -> -2; "先月" -> -1; else -> 0 })
            return result(month.atDay(1), month.plusMonths(1).atDay(1))
        }
        Regex("(?:([0-9]{4})年)?([0-9]{1,2})月").find(text)?.let {
            val month = it.groupValues[2].toInt()
            val year = it.groupValues[1].toIntOrNull() ?: (today.year + if (month < today.monthValue) 1 else 0)
            val from = YearMonth.of(year, month)
            return result(from.atDay(1), from.plusMonths(1).atDay(1))
        }
        if (Regex("[0-9]|日付|いつ").containsMatchIn(text)) CalendarReadIntent.Invalid("確認する日付を『12月19日の予定を教えて』のように指定してください。")
        else {
            interpretation = "日付の指定がないため、今日の予定を確認しました。"
            result(today)
        }
    } catch (_: Exception) {
        CalendarReadIntent.Invalid("実在する日付と、1〜31日以内の期間を指定してください。予定はまだ読み取っていません。")
    }
}
