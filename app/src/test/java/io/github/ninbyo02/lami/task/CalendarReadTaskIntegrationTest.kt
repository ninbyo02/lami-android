package io.github.ninbyo02.lami.task

import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.isCalendarReadHistory
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.skills.calendar.CalendarAgenda
import io.github.ninbyo02.lami.skills.calendar.CalendarAgendaEntry
import io.github.ninbyo02.lami.skills.calendar.CalendarQuery
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendar
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendarReader
import io.github.ninbyo02.lami.skills.calendar.calendarReadIntent
import io.github.ninbyo02.lami.ui.screens.home.modelChatHistory
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class CalendarReadTaskIntegrationTest : TaskRoomFixture() {
    private val prompt = "今週の予定を確認"
    private val zone = ZoneId.of("Asia/Tokyo")
    private val weekClock = Clock.fixed(Instant.parse("2026-12-16T05:30:00Z"), zone)
    private val plan = requireNotNull(currentWeekCalendarTask(prompt, requireNotNull(calendarReadIntent(prompt, weekClock))))
    private val week = CalendarQuery(LocalDate.parse("2026-12-14"), LocalDate.parse("2026-12-21"), zone)

    @Test fun `missing permission preserves the task and a later grant publishes one local result`() = runBlocking {
        val fixture = tasks()
        val chatId = fixture.database.chatDao().insertChat(Chat(title = "予定照会")).toInt()
        val permission = AtomicBoolean(false)
        val reads = AtomicInteger()
        val calendar = CalendarReadTask(GoogleCalendarReader {
            assertEquals(week, it)
            reads.incrementAndGet()
            agenda(it)
        }, permission::get)

        withRuntime(fixture, calendar) { runtime ->
            val id = runtime.submit("calendar-composer", chatId, plan)
            val blocked = fixture.awaitSnapshot(id) { it.task.blockedReason == TaskBlock.CALENDAR_PERMISSION_REQUIRED }
            assertTrue(blocked.task.canResume())
            assertEquals(0, reads.get())
            assertEquals(0, fixture.dao.dispatchCount(blocked.steps.single().step.id))
            assertEquals(id, runtime.submit("calendar-composer", chatId, plan))
            assertEquals(1, fixture.database.messageDao().countMessages(chatId))

            permission.set(true)
            assertEquals(CommandCode.ACCEPTED, runtime.dispatch(fixture.command(id, CommandKind.RESUME)).code)
            fixture.awaitSnapshot(id) { it.task.finalMessageId != null }
            fixture.repository.publishFinal(id)
            assertEquals(1, reads.get())
            val rows = fixture.database.messageDao().getAllMessages(chatId).first()
            assertEquals(listOf(prompt, "Googleカレンダーの予定を照会しました。"), rows.map { it.message })
            assertTrue(rows.last().isCalendarReadHistory())
            assertTrue(requireNotNull(rows.last().localSourceSummary).contains("端末だけの予定"))
            assertEquals(listOf(rows.first()), rows.modelChatHistory())
            assertEquals(listOf(rows.first()), ChatRepository(fixture.database).getRecentModelMessages(chatId, 20))
        }
    }

    @Test fun `reopen after provider dispatch resumes the stored week and time zone`() = runBlocking {
        val filename = "calendar-task-process-recovery"
        val firstDatabase = openDatabase(filename)
        val first = tasks(firstDatabase)
        val chatId = firstDatabase.chatDao().insertChat(Chat(title = "予定照会")).toInt()
        val id = first.create(plan, chatId)
        requireNotNull(first.dispatch(requireNotNull(first.claim(id))))
        closeDatabase(firstDatabase)
        clock.wall += 14 * 24 * 60 * 60 * 1000L

        val restored = tasks(openDatabase(filename), session = "restored-calendar")
        val calendar = CalendarReadTask(GoogleCalendarReader {
            assertEquals(week, it)
            agenda(it)
        }, { true })
        withRuntime(restored, calendar) { runtime ->
            restored.awaitSnapshot(id) { it.task.blockedReason == TaskBlock.RECOVERY_REQUIRED }
            assertEquals(CommandCode.ACCEPTED, runtime.dispatch(restored.command(id, CommandKind.RESUME)).code)
            val completed = restored.awaitSnapshot(id) { it.task.finalMessageId != null }
            assertEquals(TaskState.COMPLETED, completed.task.state)
            assertTrue(requireNotNull(completed.steps.single().step.outputText).contains("2026年12月14日"))
            assertEquals(2, restored.database.messageDao().countMessages(chatId))
        }
    }

    @Test fun `oversized results end at a complete line and say that some entries were omitted`() = runBlocking {
        val fixture = tasks()
        val chatId = fixture.database.chatDao().insertChat(Chat(title = "予定照会")).toInt()
        val id = fixture.create(plan, chatId)
        val step = fixture.steps(id).single()
        val calendar = CalendarReadTask(GoogleCalendarReader { query ->
            agenda(query).let { base ->
                base.copy(entries = List(100) { base.entries.single().copy(title = "予定".repeat(100)) })
            }
        }, { true })
        val result = calendar.execute(step) as StepOutcome.Success
        assertTrue(result.text.toByteArray(Charsets.UTF_8).size <= MAX_TASK_RESULT_BYTES)
        assertTrue(result.text.contains("予定の一部を表示"))
        assertFalse(result.text.contains('\uFFFD'))
    }

    @Test fun compoundReadPreservesOrderPermissionResumeIdempotencyAndLocalOnlyProjection() = runBlocking {
        val fixture = tasks()
        val chatId = fixture.database.chatDao().insertChat(Chat(title = "複合照会")).toInt()
        val raw = "LAMIの推論状態と今週の予定を確認して"
        val plan = requireNotNull(currentWeekCalendarTask(raw, requireNotNull(calendarReadIntent(raw, weekClock))))
        val permission = AtomicBoolean(false)
        val reads = AtomicInteger()
        val statuses = AtomicInteger()
        val calendar = CalendarReadTask(GoogleCalendarReader {
            assertEquals(week, it)
            reads.incrementAndGet()
            agenda(it)
        }, permission::get)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val foreground = TaskForeground()
        val runner = TaskRunner(fixture.repository, foreground, Dispatchers.Default, execute = { step ->
            when (TaskCapability.fromId(step.descriptor.capabilityId)) {
                TaskCapability.RUNTIME_STATUS -> { statuses.incrementAndGet(); StepOutcome.Success("端末内の状態") }
                TaskCapability.CALENDAR_WEEK -> calendar.execute(step)
                else -> error("Unexpected capability")
            }
        })
        val runtime = TaskRuntime(fixture.repository, runner, foreground, scope)
        runtime.onVisible(Any())
        try {
            val id = runtime.submit("compound-read", chatId, plan)
            val blocked = fixture.awaitSnapshot(id) { it.task.blockedReason == TaskBlock.CALENDAR_PERMISSION_REQUIRED }
            assertEquals(listOf(TaskCapability.RUNTIME_STATUS.id, TaskCapability.CALENDAR_WEEK.id),
                blocked.steps.map { it.step.descriptor.capabilityId })
            assertEquals(1, statuses.get())
            assertEquals(0, reads.get())
            assertEquals(id, runtime.submit("compound-read", chatId, plan))
            permission.set(true)
            assertEquals(CommandCode.ACCEPTED, runtime.dispatch(fixture.command(id, CommandKind.RESUME)).code)
            fixture.awaitSnapshot(id) { it.task.finalMessageId != null }
            fixture.repository.publishFinal(id)
            assertEquals(1, statuses.get())
            assertEquals(1, reads.get())
            val rows = fixture.database.messageDao().getAllMessages(chatId).first()
            assertEquals(raw, rows.first().message)
            assertEquals(2, rows.size)
            assertTrue(rows.last().isCalendarReadHistory())
            assertTrue(requireNotNull(rows.last().localSourceSummary).contains("端末だけの予定"))
            assertTrue(requireNotNull(rows.last().localSourceSummary).contains("端末内の状態"))
            assertEquals(listOf(rows.first()), rows.modelChatHistory())
            assertEquals(listOf(rows.first()), ChatRepository(fixture.database).getRecentModelMessages(chatId, 20))
        } finally { scope.cancel() }
    }

    private fun agenda(query: CalendarQuery) = CalendarAgenda(query, 1, listOf(CalendarAgendaEntry(
        1, GoogleCalendar(1, "テスト用", "fixture@example.invalid"), "端末だけの予定",
        query.startMillis + 3600_000, query.startMillis + 7200_000,
    )))

    private suspend fun withRuntime(fixture: Tasks, calendar: CalendarReadTask, test: suspend (TaskRuntime) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val foreground = TaskForeground()
        val runtime = TaskRuntime(
            fixture.repository, TaskRunner(fixture.repository, foreground, Dispatchers.Default, calendar::execute), foreground, scope,
        )
        runtime.onVisible(Any())
        try { test(runtime) } finally { scope.cancel() }
    }
}
