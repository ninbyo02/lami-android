package io.github.ninbyo02.lami.task

import io.github.ninbyo02.lami.db.entity.CALENDAR_HISTORY_SOURCE_PREFIX
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.laya.LayaIntentResolver
import io.github.ninbyo02.lami.laya.LayaReadIntent
import io.github.ninbyo02.lami.skills.calendar.CalendarQuery
import io.github.ninbyo02.lami.skills.calendar.CalendarReadIntent
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendarReader
import io.github.ninbyo02.lami.skills.calendar.calendarAgendaMessage
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal data class CalendarTaskRequest(val prompt: String, val query: CalendarQuery)

internal fun currentWeekCalendarTask(prompt: String, intent: CalendarReadIntent): TaskPlan? {
    val query = (intent as? CalendarReadIntent.Query)?.request ?: return null
    if ("今週" !in prompt || "読み上げ" in prompt || "読んで" in prompt || !query.isTaskWeek()) return null
    val order = LayaIntentResolver.compoundReadOrder(prompt)
    val capabilities = order?.map {
        when (it) {
            LayaReadIntent.CALENDAR_WEEK -> TaskCapability.CALENDAR_WEEK
            LayaReadIntent.RUNTIME_STATUS -> TaskCapability.RUNTIME_STATUS
        }
    } ?: listOf(TaskCapability.CALENDAR_WEEK)
    return TaskPlan(if (order == null) "今週の予定を確認" else "予定と端末内の推論状態を確認",
        capabilities, CalendarTaskRequest(prompt, query))
}

private fun CalendarQuery.isTaskWeek() =
    start.dayOfWeek == DayOfWeek.MONDAY && endExclusive == start.plusWeeks(1) && interpretation == null

internal fun CalendarQuery.toTaskInput(): String {
    require(isTaskWeek())
    return JSONObject().put("monday", start.toString()).put("zone", zone.id).toString()
}

internal fun calendarTaskQuery(input: String): CalendarQuery? = runCatching {
    val json = JSONObject(input)
    val start = LocalDate.parse(json.getString("monday"))
    CalendarQuery(start, start.plusWeeks(1), ZoneId.of(json.getString("zone"))).takeIf { it.isTaskWeek() }
}.getOrNull()

internal class CalendarReadTask(
    private val reader: GoogleCalendarReader,
    private val hasPermission: () -> Boolean,
) {
    suspend fun execute(step: TaskStep): StepOutcome {
        val query = calendarTaskQuery(step.descriptor.inputJson)
            ?: return StepOutcome.NotApplied(StepError.POLICY_CHANGED, retryable = false)
        if (!hasPermission()) return permissionRequired()
        return try {
            val agenda = reader.read(query)
            check(agenda.query == query)
            StepOutcome.Success(calendarTaskResult(calendarAgendaMessage(agenda)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            permissionRequired()
        } catch (_: Exception) {
            if (hasPermission()) StepOutcome.NotApplied(StepError.PROVIDER_ERROR, retryable = true)
            else permissionRequired()
        }
    }

    private fun permissionRequired() =
        StepOutcome.NotApplied(StepError.CALENDAR_PERMISSION_REQUIRED, retryable = false)
}

private fun calendarTaskResult(text: String): String {
    if (text.toByteArray(Charsets.UTF_8).size <= MAX_TASK_RESULT_BYTES) return text
    val notice = "\n予定の一部を表示しています。すべて見るには日付を絞って確認してください。"
    var remaining = MAX_TASK_RESULT_BYTES - notice.toByteArray(Charsets.UTF_8).size
    return buildString {
        for (line in text.lineSequence()) {
            val size = line.toByteArray(Charsets.UTF_8).size + 1
            if (size > remaining) break
            appendLine(line)
            remaining -= size
        }
        append(notice)
    }
}

internal fun calendarTaskResultMessage(chatId: Int, result: String, now: Long) = Message(
    chatId = chatId, message = "Googleカレンダーの予定を照会しました。", isSendbyMe = false,
    localSourceSummary = CALENDAR_HISTORY_SOURCE_PREFIX + JSONObject().put("taskResult", result),
    createdAtEpochMs = now, updatedAtEpochMs = now,
)
