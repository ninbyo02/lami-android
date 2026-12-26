package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.db.entity.CALENDAR_HISTORY_SOURCE_PREFIX
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.isCalendarReadHistory
import io.github.ninbyo02.lami.db.entity.isIntentMemoryReviewHistory
import io.github.ninbyo02.lami.skills.calendar.CalendarAgenda
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

private val dayLabel = DateTimeFormatter.ofPattern("M月d日（E）", Locale.JAPAN)
private val fullDayLabel = DateTimeFormatter.ofPattern("uuuu年M月d日（E）", Locale.JAPAN)
private val shortDate = DateTimeFormatter.ofPattern("M/d", Locale.JAPAN)
private val clockTime = DateTimeFormatter.ofPattern("HH:mm", Locale.JAPAN)
private val queryTime = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.JAPAN)

internal fun List<Message>?.modelChatHistory(): List<Message> =
    orEmpty().filterNot { it.isCalendarReadHistory() || it.isIntentMemoryReviewHistory() }.map { message ->
        // Calendar details use the calendar speech permission even in later turns.
        // A model-generated reply using the full history could otherwise repeat them through ordinary TTS.
        message.calendarSpeechContent()?.let { speech ->
            message.copy(message = speech.basic, localSourceSummary = null, originalResponse = null)
        } ?: message
    }

/** The model-facing message is generic. Only the local card reads this snapshot. */
internal fun calendarReadHistoryMessage(chatId: Int, prompt: String, agenda: CalendarAgenda): Message {
    val query = agenda.query
    val lastDay = query.endExclusive.minusDays(1)
    val date = if (query.start.year == lastDay.year) dayLabel else fullDayLabel
    val period = date.format(query.start) + if (query.start == lastDay) "" else "〜${date.format(lastDay)}"
    val entries = JSONArray()
    agenda.entries.map { entry ->
        val zone = if (entry.allDay) ZoneOffset.UTC else query.zone
        entry to Instant.ofEpochMilli(entry.beginMillis).atZone(zone)
    }.sortedBy { (_, start) -> start.toLocalDate() }.forEach { (entry, start) ->
        val end = Instant.ofEpochMilli(entry.endMillis).atZone(start.zone)
        val startDate = start.toLocalDate()
        val endDate = end.toLocalDate()
        val time = when {
            entry.allDay && endDate > startDate.plusDays(1) -> "${shortDate.format(start)}〜${shortDate.format(endDate.minusDays(1))} 終日"
            entry.allDay -> "終日"
            startDate == endDate -> "${clockTime.format(start)}〜${clockTime.format(end)}"
            else -> "${clockTime.format(start)}〜${shortDate.format(end)} ${clockTime.format(end)}"
        }
        entries.put(JSONObject().put("day", fullDayLabel.format(startDate)).put("time", time)
            .put("title", entry.title.take(200).replace('\n', ' ').ifBlank { "（タイトルなし）" }))
    }
    val snapshot = JSONObject().put("prompt", prompt.take(500)).put("period", period)
        .put("entries", entries).put("truncated", agenda.truncated)
    return Message(chatId = chatId, message = "Googleカレンダーの予定を確認しました。", isSendbyMe = false,
        localSourceSummary = CALENDAR_HISTORY_SOURCE_PREFIX + snapshot)
}

@Composable
internal fun CalendarReadHistoryCard(
    message: Message,
    modifier: Modifier = Modifier,
    onReadDetails: (() -> Unit)? = null,
    onStopReading: (() -> Unit)? = null,
) {
    val snapshot = remember(message.localSourceSummary) {
        runCatching { JSONObject(message.localSourceSummary.orEmpty().removePrefix(CALENDAR_HISTORY_SOURCE_PREFIX)) }.getOrNull()
    }
    val entries = snapshot?.optJSONArray("entries")
    val taskResult = snapshot?.optString("taskResult")?.takeIf { it.isNotBlank() }
    var expanded by rememberSaveable(message.messageID) { mutableStateOf(false) }
    val count = entries?.length() ?: 0
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        snapshot?.optString("prompt")?.takeIf { it.isNotBlank() }?.let {
            ChatBubble(message = it, isSentByMe = true)
        }
        Card(modifier.fillMaxWidth().testTag("calendar-read-history-card"),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Googleカレンダー", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                if (onStopReading != null) TextButton(onClick = onStopReading) { Text("再生を停止") }
                else if (onReadDetails != null) TextButton(onClick = onReadDetails, modifier = Modifier.testTag("calendar-details-read")) {
                    Text("詳細を読み上げる")
                }
                if (taskResult != null) {
                    Text("タスクで確認した予定", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { expanded = !expanded },
                        modifier = Modifier.testTag("calendar-read-history-details")) {
                        Text(if (expanded) "予定を閉じる" else "予定を見る")
                    }
                    if (expanded) Text(taskResult)
                    return@Column
                }
                if (snapshot == null || entries == null) {
                    Text("予定の履歴を表示できませんでした。")
                    return@Column
                }
                Text("${snapshot.optString("period")}の予定", style = MaterialTheme.typography.titleMedium)
                val countText = if (snapshot.optBoolean("truncated")) "${count}件を表示" else "${count}件"
                val checkedAt = queryTime.withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(message.createdAtEpochMs))
                Text("$countText ・ ${checkedAt}に確認", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (count > 0) TextButton(onClick = { expanded = !expanded },
                    modifier = Modifier.testTag("calendar-read-history-details")) {
                    Text(if (expanded) "予定を閉じる" else "予定を見る")
                }
                if (expanded) {
                    var previousDay: String? = null
                    for (index in 0 until count) {
                        val entry = entries.optJSONObject(index) ?: continue
                        val day = entry.optString("day")
                        if (day != previousDay) {
                            Text(day, style = MaterialTheme.typography.labelLarge)
                            previousDay = day
                        }
                        Text("${entry.optString("time")}　${entry.optString("title")}", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
