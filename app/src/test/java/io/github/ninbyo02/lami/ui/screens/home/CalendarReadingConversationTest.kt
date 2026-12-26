package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.calendar.*
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class CalendarReadingConversationTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-04T19:33:00Z"), ZoneId.of("Asia/Tokyo"))
    private val intent = calendarReadIntent("12月19日の予定を教えて。", clock) as CalendarReadIntent.Query
    private val calendar = GoogleCalendar(1, "自分の予定", "test@example.invalid")

    @Test fun bothReportedQuestionsReadTheProviderAndAnswerWithoutInvokingAModel() = runTest {
        val rows = mutableListOf<Pair<Int, String>>()
        var reads = 0
        val reader = GoogleCalendarReader { query ->
            reads++
            CalendarAgenda(query, 1, listOf(CalendarAgendaEntry(1, calendar, "診察", Instant.parse("2026-12-19T00:30:00Z").toEpochMilli(), Instant.parse("2026-12-19T01:30:00Z").toEpochMilli(), description = "受付場所: 19階総合受付")))
        }
        val controller = CalendarReadingConversation(this, reader, CalendarMessagePorts({ id, text, _ -> rows += id to text }, { id, text -> rows += id to text }), { true })
        for (prompt in listOf("12月19日の予定を教えて。", "19日の予定を教えて。")) {
            assertTrue(controller.submit(7, prompt, requireNotNull(calendarReadIntent(prompt, clock))))
            advanceUntilIdle()
            assertFalse(controller.active)
            assertTrue(rows.last().second.contains("09:30〜10:30　診察"))
            assertTrue(rows.last().second.contains("受付場所: 19階総合受付"))
            assertEquals(7, rows.last().first)
        }
        assertEquals(2, reads)
    }

    @Test fun permissionIsRequestedOnlyWhenMissingAndGrantingItContinuesTheSameRead() = runTest {
        var allowed = false
        var reads = 0
        val answers = mutableListOf<String>()
        val controller = CalendarReadingConversation(this, GoogleCalendarReader { reads++; CalendarAgenda(it, 1, emptyList()) },
            CalendarMessagePorts({ _, _, _ -> }, { _, text -> answers += text }), { allowed })
        controller.submit(7, "19日の予定を教えて", intent)
        advanceUntilIdle()
        assertEquals(CalendarReadingStage.PERMISSION, controller.pending?.stage)
        assertEquals(0, reads)
        allowed = true
        controller.permissionResult(controller.pending!!.id, true)
        advanceUntilIdle()
        assertEquals(1, reads)
        assertTrue(answers.single().contains("予定は見つかりませんでした"))
    }

    @Test fun deniedPermissionAndProviderFailureAreNotReportedAsNoAppointments() = runTest {
        val answers = mutableListOf<String>()
        val reader = GoogleCalendarReader { error("Provider failed") }
        val ports = CalendarMessagePorts({ _, _, _ -> }, { _, text -> answers += text })
        val denied = CalendarReadingConversation(this, reader, ports, { false })
        denied.submit(7, "19日の予定を教えて", intent)
        advanceUntilIdle()
        denied.permissionResult(denied.pending!!.id, false)
        advanceUntilIdle()
        assertTrue(answers.single().contains("読み取りを許可"))
        val failed = CalendarReadingConversation(this, reader, ports, { true })
        failed.submit(7, "19日の予定を教えて", intent)
        advanceUntilIdle()
        assertTrue(answers.last().contains("予定がないことは確認できていません"))
        assertTrue(answers.none { "予定は見つかりませんでした" in it })
    }

    @Test fun invalidDatesNeverRequestPermissionOrReadTheProvider() = runTest {
        val answers = mutableListOf<String>()
        val controller = CalendarReadingConversation(this, GoogleCalendarReader { error("Invalid date must not query") },
            CalendarMessagePorts({ _, _, _ -> }, { _, text -> answers += text }), { error("Invalid date must not request access") })
        controller.submit(7, "2月30日の予定を教えて", CalendarReadIntent.Invalid("日付を確認してください。"))
        advanceUntilIdle()
        assertEquals(listOf("日付を確認してください。"), answers)
        assertFalse(controller.active)
    }

    @Test fun navigationDropsLateCalendarDataAndPermissionCallbacks() = runTest {
        val gate = CompletableDeferred<Unit>()
        val answers = mutableListOf<String>()
        val controller = CalendarReadingConversation(this, GoogleCalendarReader { gate.await(); CalendarAgenda(it, 1, emptyList()) },
            CalendarMessagePorts({ _, _, _ -> }, { _, text -> answers += text }), { true })
        controller.submit(7, "19日の予定を教えて", intent)
        runCurrent()
        val id = controller.pending!!.id
        controller.close()
        controller.permissionResult(id, true)
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(answers.isEmpty())
        assertFalse(controller.active)
    }

    @Test fun aReadUsesOneDisplayAndSpeechResultWithoutProducingADuplicateAssistant() = runTest {
        val results = mutableListOf<Triple<Int, String, String>>()
        val reader = GoogleCalendarReader { query -> CalendarAgenda(query, 1, listOf(CalendarAgendaEntry(1, calendar, "診察",
            Instant.parse("2026-12-19T00:30:00Z").toEpochMilli(), Instant.parse("2026-12-19T01:30:00Z").toEpochMilli()))) }
        val controller = CalendarReadingConversation(this, reader, CalendarMessagePorts(
            { _, _, _ -> }, { _, _ -> error("A spoken result must not insert a second plain assistant") },
            { id, text, speech -> results += Triple(id, text, speech) }), { true })
        controller.submit(7, "19日の予定を教えて", intent)
        advanceUntilIdle()
        assertEquals(1, results.size)
        assertEquals(7, results.single().first)
        assertTrue(results.single().second.contains("09:30〜10:30"))
        assertTrue(results.single().third.contains("9時30分から10時30分まで、予定"))
        assertFalse(results.single().third.contains("診察"))
    }

    @Test fun explicitDetailIntentIsDeliveredWithTheSameCalendarResultForConsent() = runTest {
        val received = mutableListOf<Pair<CalendarSpeechContent, Boolean>>()
        val reader = GoogleCalendarReader { query -> CalendarAgenda(query, 1, listOf(CalendarAgendaEntry(1, calendar, "診察（医院名）",
            Instant.parse("2026-12-19T00:30:00Z").toEpochMilli(), Instant.parse("2026-12-19T01:30:00Z").toEpochMilli(),
            location = "医院名", description = "担当医師: 医師名"))) }
        val controller = CalendarReadingConversation(this, reader, CalendarMessagePorts(
            user = { _, _, _ -> }, assistant = { _, _ -> error("Unexpected reply") },
            assistantWithCalendarSpeech = { _, _, speech, requested -> received += speech to requested }), { true })
        controller.submit(7, "19日の予定の場所とメモまで読み上げて", intent)
        advanceUntilIdle()
        val (speech, requested) = received.single()
        assertTrue(requested)
        assertFalse(speech.basic.contains("医院名"))
        assertFalse(speech.basic.contains("医師名"))
        assertTrue(speech.details.contains("医師名"))
    }

    @Test fun closingAReadBeforeItsResultPreventsLateSpeech() = runTest {
        val gate = CompletableDeferred<Unit>()
        val spoken = mutableListOf<String>()
        val controller = CalendarReadingConversation(this, GoogleCalendarReader { gate.await(); CalendarAgenda(it, 1, emptyList()) },
            CalendarMessagePorts({ _, _, _ -> }, { _, _ -> error("No late result") }, { _, _, speech -> spoken += speech }), { true })
        controller.submit(7, "19日の予定を教えて", intent)
        runCurrent()
        controller.close()
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(spoken.isEmpty())
    }

    @Test fun aDeferredReadKeepsItsReplyAndHistoryUntilItIsClaimedOnce() = runTest {
        val agenda = CalendarAgenda(intent.request, 1, emptyList())
        val reads = CompletableDeferred<CalendarAgenda>()
        val history = mutableListOf<CalendarAgenda>()
        val controller = CalendarReadingConversation(this, GoogleCalendarReader { reads.await() },
            CalendarMessagePorts(
                user = { _, _, _ -> },
                assistant = { _, _ -> error("The live caller owns delivery") },
                recordReadHistory = { _, _, result -> history += result },
            ), { true })
        assertTrue(controller.submit(7, "19日の予定を教えて", intent, deferReply = true))
        val request = checkNotNull(controller.pending)
        runCurrent()
        assertEquals(CalendarReadingStage.READING, controller.pending?.stage)
        assertNull(controller.takeReadyReply(request.id))

        reads.complete(agenda)
        runCurrent()
        assertEquals(CalendarReadingStage.READY, controller.pending?.stage)
        assertTrue(history.isEmpty())
        assertNull(controller.takeReadyReply("different-request"))
        val result = checkNotNull(controller.takeReadyReply(request.id))
        assertTrue(result.text.contains("予定は見つかりませんでした"))
        assertTrue(result.speech.contains("予定は見つかりませんでした"))
        assertNull(controller.takeReadyReply(request.id))
        advanceUntilIdle()
        assertEquals(listOf(agenda), history)
        assertFalse(controller.active)
    }

    @Test fun cancelDropsAProviderResultAndQueuedReplyWithoutAffectingANewerRequest() = runTest {
        val first = CompletableDeferred<Unit>()
        var reads = 0
        val controller = CalendarReadingConversation(this, GoogleCalendarReader {
            if (++reads == 1) withContext(NonCancellable) { first.await() }
            CalendarAgenda(it, 1, emptyList())
        }, CalendarMessagePorts(user = { _, _, _ -> }, assistant = { _, _ -> error("Unexpected reply") },
            recordReadHistory = { _, _, _ -> error("A cancelled result must never be saved") }), { true })
        assertTrue(controller.submit(7, "最初の予定を教えて", intent, deferReply = true))
        val oldId = checkNotNull(controller.pending).id
        runCurrent()
        assertTrue(controller.cancel(oldId))
        assertTrue(controller.submit(7, "別の予定を教えて", intent, deferReply = true))
        val newId = checkNotNull(controller.pending).id
        runCurrent()
        first.complete(Unit)
        runCurrent()
        assertNull(controller.takeReadyReply(oldId))
        assertFalse(controller.cancel(oldId))
        assertEquals(newId, controller.pending?.id)
        assertEquals(CalendarReadingStage.READY, controller.pending?.stage)
        assertTrue(controller.cancel(newId))
        assertNull(controller.takeReadyReply(newId))
        advanceUntilIdle()
        assertFalse(controller.active)
    }
    @Test fun compoundReadDoesNotSilentlyExecuteOnlyCalendarWhenTasksAreUnavailable() = runTest {
        val raw = "今週の予定とLAMIの推論状態を確認して"
        val answers = mutableListOf<String>()
        var reads = 0
        val controller = CalendarReadingConversation(this, GoogleCalendarReader {
            reads++; CalendarAgenda(it, 1, emptyList())
        }, CalendarMessagePorts({ _, _, _ -> }, { _, text -> answers += text }), { true })
        assertTrue(controller.submit(7, raw, requireNotNull(calendarReadIntent(raw, clock))))
        advanceUntilIdle()
        assertEquals(0, reads)
        assertTrue(answers.single().contains("まだ確認していません"))
    }

    @Test fun compoundReadSubmitsTheExistingTaskBridgeAndNeverCallsCalendarDirectly() = runTest {
        val raw = "今週の予定とLAMIの推論状態を確認して"
        val plans = mutableListOf<io.github.ninbyo02.lami.task.TaskPlan>()
        val controller = CalendarReadingConversation(this, GoogleCalendarReader { error("No direct read") },
            CalendarMessagePorts({ _, _, _ -> error("Task owns the raw prompt") }, { _, _ -> error("No direct result") }),
            { true }, submitWeekTask = { _, id, plan ->
                assertEquals(7, id); plans += plan
            })
        assertTrue(controller.submit(7, raw, requireNotNull(calendarReadIntent(raw, clock))))
        advanceUntilIdle()
        assertEquals(listOf("local.calendar.week", "local.runtime.status"), plans.single().steps.map { it.id })
        assertEquals(raw, plans.single().calendarRequest?.prompt)
        assertFalse(controller.active)
    }
}
