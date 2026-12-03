package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

internal const val MAX_ABSOLUTE_LIGHTING_AHEAD_MS = 48 * 3_600_000L
internal enum class ClockTimeAmbiguity { NEXT_OCCURRENCE, TWENTY_FOUR_HOUR, REQUIRE_PERIOD }
internal sealed class ScheduledLightingTime {
    data class Minutes(val minutes: Int) : ScheduledLightingTime()
    data class At(val epochMs: Long) : ScheduledLightingTime()
    data class Invalid(val message: String) : ScheduledLightingTime()
}

/** Resolve only an entire, explicit time expression; no model output or chat history is used. */
internal fun scheduledLightingTime(
    expression: String,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    ambiguity: ClockTimeAmbiguity = ClockTimeAmbiguity.NEXT_OCCURRENCE,
): ScheduledLightingTime {
    val text = Normalizer.normalize(expression, Normalizer.Form.NFKC).replace(Regex("\\s+"), "").trimEnd('、', ',')
    val integer = "[0-9〇零一二三四五六七八九十百千]+"
    val relative = Regex("^((?:$integer(?:時間半|時間|分)){1,2})後(?:に)?$").matchEntire(text)
    if (relative != null) {
        val duration = parseTimerDuration(relative.groupValues[1])
        return if (duration != null && duration >= 60_000 && duration % 60_000 == 0L)
            ScheduledLightingTime.Minutes((duration / 60_000).toInt()) else invalidLightingTime()
    }
    var time = text.removeSuffix("に").removeSuffix("から")
    val day = Regex("^(今日|きょう|本日|明日|あした|あす)(?:の)?").find(time)
    val tomorrow = day?.groupValues?.get(1) in setOf("明日", "あした", "あす")
    if (day != null) time = time.substring(day.range.last + 1)
    val periodMatch = Regex("^(午前|午後|今夜|今晩|今朝|朝|昼|夕方|夜)(?:の)?").find(time)
    val period = periodMatch?.groupValues?.get(1)
    if (periodMatch != null) time = time.substring(periodMatch.range.last + 1)
    val japanese = Regex("^($integer)時(?:(?:($integer)分)|(半))?$").matchEntire(time)
    val colon = Regex("^([0-9]{1,2}):([0-9]{2})$").matchEntire(time)
    val rawHour = japanese?.groupValues?.get(1) ?: colon?.groupValues?.get(1) ?: return invalidLightingTime()
    val hour = timerNumber(rawHour)?.takeIf { it in 0L..24L }?.toInt() ?: return invalidLightingTime()
    val minute = if (japanese?.groupValues?.get(3) == "半") 30 else
        (japanese?.groupValues?.get(2)?.takeIf { it.isNotEmpty() } ?: colon?.groupValues?.get(2))?.let {
            timerNumber(it)?.takeIf { number -> number in 0L..59L }?.toInt() ?: return invalidLightingTime()
        } ?: 0
    if (hour == 24 && (minute != 0 || period != null)) return invalidLightingTime()
    if (tomorrow && period in setOf("今夜", "今晩", "今朝")) return invalidLightingTime()
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val fixedDay = day != null || period in setOf("今夜", "今晩", "今朝")
    val ambiguous = period == null && day == null && colon == null && !rawHour.startsWith("0") && hour in 1..12
    if (ambiguous && ambiguity == ClockTimeAmbiguity.REQUIRE_PERIOD)
        return ScheduledLightingTime.Invalid("午前・午後を指定してください。『午前${hour}時に照明を点灯にして』『午後${hour}時に照明を点灯にして』のように指定できます。予約していません。")
    val hours = when (period) {
        "午前" -> if (hour <= 12) listOf(hour % 12) else return invalidLightingTime()
        "朝", "今朝" -> if (hour <= 12) listOf(hour) else return invalidLightingTime()
        "午後", "昼" -> listOf(if (hour <= 12) hour % 12 + 12 else hour)
        "夜", "夕方", "今夜", "今晩" -> listOf(when (hour) { 0, 12 -> 24; in 1..11 -> hour + 12; else -> hour })
        else -> if (ambiguous && ambiguity == ClockTimeAmbiguity.NEXT_OCCURRENCE) listOf(hour % 12, hour % 12 + 12) else listOf(hour)
    }
    val dates = if (fixedDay) listOf(today.plusDays(if (tomorrow) 1 else 0)) else listOf(today, today.plusDays(1))
    val candidates = dates.flatMap { date -> hours.flatMap { resolved ->
        val local = LocalDateTime.of(if (resolved == 24) date.plusDays(1) else date, LocalTime.of(resolved % 24, minute))
        // Reject a nonexistent local time; choose the first future occurrence during a DST overlap.
        zone.rules.getValidOffsets(local).map { local.toInstant(it).toEpochMilli() }
    } }.filter { it > nowMs && it - nowMs <= MAX_ABSOLUTE_LIGHTING_AHEAD_MS }
    val selected = candidates.minOrNull() ?: return ScheduledLightingTime.Invalid(
        "指定の時刻は過ぎているか、端末のタイムゾーンでは使えません。今日または明日の時刻を指定してください。予約していません。")
    return ScheduledLightingTime.At(selected)
}

private fun invalidLightingTime() = ScheduledLightingTime.Invalid(
    "『21時に照明を点灯にして』『明日の朝7時に照明を消して』『1時間後に照明を全灯にして』のように指定してください。予約していません。")
