package io.github.ninbyo02.lami.skills.calendar

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class CalendarAgendaEntry(
    val eventId: Long,
    val calendar: GoogleCalendar,
    val title: String,
    val beginMillis: Long,
    val endMillis: Long,
    val allDay: Boolean = false,
    val location: String = "",
    val description: String = "",
)

internal data class CalendarAgenda(val query: CalendarQuery, val calendarCount: Int, val entries: List<CalendarAgendaEntry>, val truncated: Boolean = false)
internal fun interface GoogleCalendarReader { suspend fun read(query: CalendarQuery): CalendarAgenda }

internal fun CalendarAgendaEntry.overlaps(query: CalendarQuery): Boolean {
    val start = if (allDay) query.allDayStartMillis else query.startMillis
    val end = if (allDay) query.allDayEndMillis else query.endMillis
    return beginMillis < end && (endMillis > start || beginMillis == endMillis && beginMillis >= start)
}

internal fun calendarAgendaMessage(agenda: CalendarAgenda): String {
    val query = agenda.query
    val day = DateTimeFormatter.ofPattern("uuuu年M月d日（E）", Locale.JAPAN)
    val range = day.format(query.start) + if (query.endExclusive == query.start.plusDays(1)) "" else "〜${day.format(query.endExclusive.minusDays(1))}"
    if (agenda.calendarCount == 0) return "$range の予定を確認しようとしましたが、読み取れるGoogleカレンダーがありません。端末のGoogleアカウントとカレンダー同期を確認してください。"
    return buildString {
        appendLine(if (agenda.entries.isEmpty()) "$range の予定は見つかりませんでした。" else "$range の予定です。")
        query.interpretation?.let { appendLine(it) }
        for (entry in agenda.entries) {
            val zone = if (entry.allDay) ZoneOffset.UTC else query.zone
            val start = Instant.ofEpochMilli(entry.beginMillis).atZone(zone)
            val end = Instant.ofEpochMilli(entry.endMillis).atZone(zone)
            val time = DateTimeFormatter.ofPattern("HH:mm", Locale.JAPAN)
            val shortDate = DateTimeFormatter.ofPattern("M/d（E）", Locale.JAPAN)
            val label = when {
                entry.allDay && end.toLocalDate() <= start.toLocalDate().plusDays(1) ->
                    if (query.endExclusive == query.start.plusDays(1)) "終日" else "${shortDate.format(start)} 終日"
                entry.allDay -> "${shortDate.format(start)}〜${shortDate.format(end.minusDays(1))} 終日"
                query.endExclusive == query.start.plusDays(1) && start.toLocalDate() == query.start && end.toLocalDate() == query.start -> "${time.format(start)}〜${time.format(end)}"
                else -> "${shortDate.format(start)} ${time.format(start)}〜${shortDate.format(end)} ${time.format(end)}"
            }
            appendLine()
            appendLine("・$label　${entry.title.replace('\n', ' ').ifBlank { "（タイトルなし）" }}")
            if (entry.location.isNotBlank()) appendLine("  場所: ${entry.location}")
            if (entry.description.isNotBlank()) appendLine("  メモ: ${entry.description.take(1500)}")
            appendLine("  カレンダー: ${entry.calendar.name}")
        }
        if (agenda.truncated) appendLine("\n予定が多いため先頭100件を表示しています。日付を絞って確認してください。")
        append("\n端末に同期されているGoogleカレンダーを確認しました（${query.zone.id}）。")
    }
}
