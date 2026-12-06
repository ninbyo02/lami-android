package io.github.ninbyo02.lami.skills.calendar

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Speak appointment facts; sync status, account identifiers and time-zone IDs stay on screen. */
internal fun calendarAgendaSpeech(agenda: CalendarAgenda): String {
    if (agenda.calendarCount == 0) return calendarAgendaMessage(agenda)
    val query = agenda.query
    val range = spokenDate(query.start) + if (query.endExclusive == query.start.plusDays(1)) "" else "から${spokenDate(query.endExclusive.minusDays(1))}まで"
    return buildString {
        append(if (agenda.entries.isEmpty()) "${range}の予定は見つかりませんでした。" else "${range}の予定をお伝えするね。")
        for (entry in agenda.entries) {
            val zone = if (entry.allDay) ZoneOffset.UTC else query.zone
            append(' ')
            append(entrySpeech(entry.title, entry.beginMillis, entry.endMillis, zone, entry.allDay, entry.location, entry.description,
                showDates = query.endExclusive != query.start.plusDays(1) || Instant.ofEpochMilli(entry.beginMillis).atZone(zone).toLocalDate() != query.start))
        }
        if (agenda.truncated) append(" 予定が多いため先頭100件を読み上げました。日付を絞って確認してください。")
    }
}

internal fun calendarSavedSpeech(receipt: CalendarSaveReceipt): String {
    val event = receipt.event
    val zone = runCatching { ZoneId.of(event.timeZone) }.getOrDefault(ZoneId.systemDefault())
    return buildString {
        append(if (receipt.alreadyExists) "同じ予定が既に登録されています。" else "グーグルカレンダーに予定を保存したよ。")
        append(spokenDate(Instant.ofEpochMilli(event.startMillis).atZone(zone).toLocalDate()))
        append('。')
        append(entrySpeech(event.title, event.startMillis, event.endMillis, zone, false, event.location, event.description, showDates = false))
    }
}

private fun spokenDate(date: LocalDate): String = DateTimeFormatter.ofPattern("uuuu年M月d日、EEEE", Locale.JAPAN).format(date)
private fun spokenTime(value: ZonedDateTime): String = "${value.hour}時" +
    (if (value.minute == 0) "" else "${value.minute}分") + (if (value.second == 0) "" else "${value.second}秒")

private fun entrySpeech(title: String, begin: Long, end: Long, zone: ZoneId, allDay: Boolean, location: String, description: String, showDates: Boolean): String {
    val from = Instant.ofEpochMilli(begin).atZone(zone)
    val until = Instant.ofEpochMilli(end).atZone(zone)
    val multipleDays = from.toLocalDate() != until.toLocalDate()
    val dateFormat = DateTimeFormatter.ofPattern(if (from.year != until.year) "uuuu年M月d日" else "M月d日", Locale.JAPAN)
    val time = when {
        allDay && until.toLocalDate() > from.toLocalDate().plusDays(1) -> "${dateFormat.format(from)}から${dateFormat.format(until.minusDays(1))}まで、終日"
        allDay -> (if (showDates) "${dateFormat.format(from)}、" else "") + "終日"
        multipleDays || showDates -> "${dateFormat.format(from)}${spokenTime(from)}から${dateFormat.format(until)}${spokenTime(until)}まで"
        else -> "${spokenTime(from)}から${spokenTime(until)}まで"
    }
    return buildString {
        append("$time、${title.replace('\n', ' ').ifBlank { "タイトルなしの予定" }}。")
        if (location.isNotBlank()) append("場所は、${location.trimEnd('。')}だよ。")
        if (description.isNotBlank()) append("メモもお伝えするね。${spokenMemo(description)}")
    }
}

private val memoLabel = Regex("^(担当医師|診察担当医師|診療担当医師|受付場所)[ \\t　]*[:：][ \\t　]*")
private val receptionFloor = Regex("([0-9０-９]+階)(?=総合受付)")

private fun spokenMemo(description: String): String = description.take(1500).lineSequence()
    .map(String::trim).filter(String::isNotEmpty).joinToString("\n") { line ->
        val sentence = memoLabel.replace(line) { "${it.groupValues[1]}は、" }
        receptionFloor.replace(sentence, "$1の").trimEnd('。') + "。"
    }
