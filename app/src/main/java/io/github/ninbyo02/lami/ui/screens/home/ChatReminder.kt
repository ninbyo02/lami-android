package io.github.ninbyo02.lami.ui.screens.home

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val reminderDateTime = Regex(
    """(今日|明日|あした|明後日|あさって|(?:(\d{4})年)?(\d{1,2})月(\d{1,2})日)の?[,、]?(午前|午後|朝|夜)?(\d{1,2})(?:時(?:(\d{1,2})分|(半))?|:(\d{2}))に[,、]?(.*)"""
)
private val reminderCommand = Regex("""(.*?)(?:ことを|ように|と|を)?(?:リマインドして|通知して|知らせて|リマインダーを設定して)""")
private val reminderFormat = DateTimeFormatter.ofPattern("uuuu年M月d日 HH:mm", Locale.JAPAN)

internal fun reminderTimeLabel(epochMs: Long): String =
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(reminderFormat)

/** Only a complete dated statement or command can schedule a one-shot notification. */
internal fun chatReminderRequest(text: String, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): ChatTimerRequest? {
    val invalid = ChatTimerRequest.Invalid("リマインダーは登録していません。「明日の朝8時に会社に向かう予定です」のように、未来の日時を1つ指定してください。")
    val match = reminderDateTime.matchEntire(text) ?: return if (
        text.endsWith("リマインドして") || text.endsWith("リマインダーを設定して") ||
        (text.contains(Regex("時|:")) && (text.endsWith("通知して") || text.endsWith("知らせて")))
    ) invalid else null
    val fields = match.groupValues
    val body = fields[10]
    val title = when {
        body.endsWith("予定です") -> body.removeSuffix("予定です")
        body == "教えて" -> ""
        else -> reminderCommand.matchEntire(body)?.groupValues?.get(1) ?: return null
    }.ifBlank { "指定した時刻になりました" }
    if (title.length > 160 || Regex("""[。!?]|\d(?:時|:)|リマインドして|通知して|知らせて""").containsMatchIn(title)) return invalid

    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    return try {
        val date = when (fields[1]) {
            "今日" -> today
            "明日", "あした" -> today.plusDays(1)
            "明後日", "あさって" -> today.plusDays(2)
            else -> LocalDate.of(fields[2].toIntOrNull() ?: today.year, fields[3].toInt(), fields[4].toInt())
        }
        val hour = fields[6].toInt()
        val hour24 = when (fields[5]) {
            "" -> hour
            "午前", "朝" -> if (hour in 0..12) hour % 12 else return invalid
            "夜" -> if (hour in 1..11) hour + 12 else return invalid
            else -> if (hour in 0..12) hour % 12 + 12 else return invalid
        }
        val minute = fields[7].toIntOrNull() ?: fields[9].toIntOrNull() ?: if (fields[8] == "半") 30 else 0
        val local = date.atTime(hour24, minute)
        val offset = zone.rules.getValidOffsets(local).singleOrNull() ?: return invalid
        val deadline = local.toInstant(offset).toEpochMilli()
        if (deadline <= nowMs) invalid else ChatTimerRequest.Reminder(deadline, title)
    } catch (_: DateTimeException) {
        invalid
    }
}
