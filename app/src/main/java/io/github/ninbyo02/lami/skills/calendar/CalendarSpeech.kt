package io.github.ninbyo02.lami.skills.calendar

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class CalendarSpeechLevel { TIMES, TITLES, DETAILS }

internal data class CalendarSpeechContent(val basic: String, val titles: String, val details: String) {
    val hasDetails: Boolean get() = details != basic
}

internal fun calendarAgendaSpeechContent(agenda: CalendarAgenda) = CalendarSpeechContent(
    calendarAgendaSpeech(agenda, CalendarSpeechLevel.TIMES),
    calendarAgendaSpeech(agenda, CalendarSpeechLevel.TITLES),
    calendarAgendaSpeech(agenda, CalendarSpeechLevel.DETAILS),
)

internal fun calendarSavedSpeechContent(receipt: CalendarSaveReceipt) = CalendarSpeechContent(
    calendarSavedSpeech(receipt, CalendarSpeechLevel.TIMES),
    calendarSavedSpeech(receipt, CalendarSpeechLevel.TITLES),
    calendarSavedSpeech(receipt, CalendarSpeechLevel.DETAILS),
)

/** Speak appointment facts; sync status, account identifiers and time-zone IDs stay on screen. */
internal fun calendarAgendaSpeech(agenda: CalendarAgenda, level: CalendarSpeechLevel = CalendarSpeechLevel.DETAILS): String {
    if (agenda.calendarCount == 0) return calendarAgendaMessage(agenda)
    val query = agenda.query
    val singleDay = query.endExclusive == query.start.plusDays(1)
    val range = spokenDate(query.start) + if (singleDay) "" else "から${spokenDate(query.endExclusive.minusDays(1))}まで"
    val entriesByDay = agenda.entries.map { entry ->
        val zone = if (entry.allDay) ZoneOffset.UTC else query.zone
        entry to Instant.ofEpochMilli(entry.beginMillis).atZone(zone)
    }.groupBy { (_, start) -> start.toLocalDate() }.toSortedMap()
    return buildString {
        append(when {
            agenda.entries.isEmpty() -> "${range}の予定は見つかりませんでした。"
            level == CalendarSpeechLevel.TIMES -> "${range}の予定を${agenda.entries.size}件確認したよ。"
            else -> "${range}の予定をお伝えするね。"
        })
        var announcedDay = query.start.takeIf { singleDay }
        for ((day, entries) in entriesByDay) {
            for ((entry, start) in entries) {
                val end = Instant.ofEpochMilli(entry.endMillis).atZone(start.zone)
                append(' ')
                append(entrySpeech(entry.title, start, end, entry.allDay, entry.location, entry.description, level,
                    showStartDate = day != announcedDay))
                announcedDay = day
            }
        }
        if (agenda.truncated) append(" 予定が多いため先頭100件を読み上げました。日付を絞って確認してください。")
        if (agenda.entries.isNotEmpty() && level == CalendarSpeechLevel.TIMES) {
            append(" 詳細は画面で確認するか、詳細の読み上げを頼んでね。")
        }
    }
}

internal fun calendarSavedSpeech(receipt: CalendarSaveReceipt, level: CalendarSpeechLevel = CalendarSpeechLevel.DETAILS): String {
    val event = receipt.event
    val zone = runCatching { ZoneId.of(event.timeZone) }.getOrDefault(ZoneId.systemDefault())
    val start = Instant.ofEpochMilli(event.startMillis).atZone(zone)
    val end = Instant.ofEpochMilli(event.endMillis).atZone(zone)
    return buildString {
        append(if (receipt.alreadyExists) "同じ予定が既に登録されています。" else "グーグルカレンダーに予定を保存したよ。")
        append(spokenDate(start.toLocalDate()))
        append('。')
        append(entrySpeech(event.title, start, end, false, event.location, event.description, level,
            showStartDate = start.toLocalDate() != end.toLocalDate()))
        if (level == CalendarSpeechLevel.TIMES) append(" 詳細は画面で確認するか、詳細の読み上げを頼んでね。")
    }
}

private fun spokenDate(date: LocalDate): String = DateTimeFormatter.ofPattern("uuuu年M月d日、EEEE", Locale.JAPAN).format(date)
private fun spokenTime(value: ZonedDateTime): String = "${value.hour}時" +
    (if (value.minute == 0) "" else "${value.minute}分") + (if (value.second == 0) "" else "${value.second}秒")

private fun entrySpeech(title: String, from: ZonedDateTime, until: ZonedDateTime, allDay: Boolean, location: String, description: String, level: CalendarSpeechLevel, showStartDate: Boolean): String {
    val multipleDays = from.toLocalDate() != until.toLocalDate()
    val dateFormat = DateTimeFormatter.ofPattern(if (from.year != until.year) "uuuu年M月d日" else "M月d日", Locale.JAPAN)
    val startDate = if (showStartDate) dateFormat.format(from) else null
    val time = when {
        allDay && until.toLocalDate() > from.toLocalDate().plusDays(1) ->
            (startDate?.let { "${it}から" } ?: "") + "${dateFormat.format(until.minusDays(1))}まで、終日"
        allDay -> (startDate?.let { "$it、" } ?: "") + "終日"
        multipleDays -> "${startDate.orEmpty()}${spokenTime(from)}から${dateFormat.format(until)}${spokenTime(until)}まで"
        else -> (startDate?.let { "$it、" } ?: "") + "${spokenTime(from)}から${spokenTime(until)}まで"
    }
    return buildString {
        val spokenTitle = if (level == CalendarSpeechLevel.TIMES) "予定" else title.replace('\n', ' ').ifBlank { "タイトルなしの予定" }
        append("$time、$spokenTitle。")
        if (level == CalendarSpeechLevel.DETAILS) {
            if (location.isNotBlank()) append("場所は、${location.trimEnd('。')}だよ。")
            if (description.isNotBlank()) append("メモもお伝えするね。${spokenMemo(description)}")
        }
    }
}

private val memoLabel = Regex("^(担当医師|診察担当医師|診療担当医師|受付場所)[ \\t　]*[:：][ \\t　]*")
private val receptionFloor = Regex("([0-9０-９]+階)(?=総合受付)")

private fun spokenMemo(description: String): String = description.take(1500).lineSequence()
    .map(String::trim).filter(String::isNotEmpty).joinToString("\n") { line ->
        val sentence = memoLabel.replace(line) { "${it.groupValues[1]}は、" }
        receptionFloor.replace(sentence, "$1の").trimEnd('。') + "。"
    }
