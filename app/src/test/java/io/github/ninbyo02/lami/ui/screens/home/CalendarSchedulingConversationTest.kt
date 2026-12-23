package io.github.ninbyo02.lami.ui.screens.home

import android.net.Uri
import io.github.ninbyo02.lami.skills.calendar.CalendarAppointmentDraft
import io.github.ninbyo02.lami.skills.calendar.CalendarEvent
import io.github.ninbyo02.lami.skills.calendar.CalendarPreparedInput
import io.github.ninbyo02.lami.skills.calendar.CalendarSaveReceipt
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendar
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendarStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class CalendarSchedulingConversationTest {
    private val draft = CalendarAppointmentDraft("診察", "2026-12-19", "09:30", "2026-12-19", "10:30", "Asia/Tokyo")
    private val calendar = GoogleCalendar(12, "予定", "user@example.invalid")
    private class Store(val calendar: GoogleCalendar) : GoogleCalendarStore {
        var writes = 0
        var gate: CompletableDeferred<Unit>? = null
        var fail = false
        override suspend fun calendars() = listOf(calendar)
        override suspend fun save(calendarId: Long, event: CalendarEvent): CalendarSaveReceipt {
            writes++
            gate?.await()
            if (fail) error("Simulated provider failure")
            return CalendarSaveReceipt(Uri.parse("content://com.android.calendar/events/123"), calendar, event, false)
        }
    }

    @Test fun preparingAndPermissionAndDiscoveryNeverWriteAndCancellingNeedsNoModel() = runTest {
        val store = Store(calendar)
        val rows = mutableListOf<Pair<Int, String>>()
        val controller = CalendarSchedulingConversation(this, { _, _ -> CalendarPreparedInput(draft, "") }, store,
            CalendarMessagePorts({ id, text, _ -> rows += id to text }, { id, text -> rows += id to text }))
        assertTrue(controller.open(7, "この予約をスケジュールして", emptyList()))
        advanceUntilIdle()
        assertNotNull(controller.pending)
        controller.permissionDenied()
        assertEquals(0, store.writes)
        controller.loadCalendars()
        advanceUntilIdle()
        assertEquals(listOf(calendar), controller.calendars)
        assertEquals(0, store.writes)
        assertTrue(rows.none { "保存しました" in it.second })
        controller.dismiss()
        assertFalse(controller.active)
        assertEquals(0, store.writes)
    }

    @Test fun imageFacilityReviewCannotBeSkippedByDroppingTheFlagFromTheEditedDraft() = runTest {
        val source = draft.copy(facilityName = "テスト眼科クリニック", facilityReviewRequired = true, facilityNameConfirmed = false)
        val store = Store(calendar)
        val controller = CalendarSchedulingConversation(this, { _, _ -> CalendarPreparedInput(source, "元画像の病院名") }, store,
            CalendarMessagePorts({ _, _, _ -> }, { _, _ -> }))
        controller.open(7, "カレンダーに登録して", emptyList())
        advanceUntilIdle()
        controller.loadCalendars()
        advanceUntilIdle()
        controller.save(source.copy(facilityReviewRequired = false), calendar.id)
        advanceUntilIdle()
        assertEquals(0, store.writes)
        assertTrue(controller.failure.orEmpty().contains("元画像と照合"))
        controller.save(source.copy(facilityNameConfirmed = true), calendar.id)
        advanceUntilIdle()
        assertEquals(1, store.writes)
    }

    @Test fun missingFieldsAndUnselectedDestinationCannotCommitAndDoubleTapSavesOnlyOnce() = runTest {
        val store = Store(calendar)
        val rows = mutableListOf<Pair<Int, String>>()
        val controller = CalendarSchedulingConversation(this, { _, _ -> CalendarPreparedInput(draft, "") }, store,
            CalendarMessagePorts({ _, _, _ -> }, { id, text -> rows += id to text }))
        controller.open(7, "カレンダーに登録して", emptyList())
        advanceUntilIdle()
        controller.loadCalendars()
        advanceUntilIdle()
        controller.save(draft, null)
        controller.save(draft.copy(endTime = ""), calendar.id)
        assertEquals(0, store.writes)
        controller.save(draft, calendar.id)
        controller.save(draft, calendar.id)
        advanceUntilIdle()
        assertEquals(1, store.writes)
        assertNotNull(controller.receipt)
        assertNull(controller.pending)
        assertTrue(rows.last().second.startsWith("端末のGoogleカレンダーに予定を保存しました。"))
        assertEquals(7, rows.last().first)
    }

    @Test fun failedProviderKeepsReviewOpenAndNeverClaimsACompletedBooking() = runTest {
        val store = Store(calendar).apply { fail = true }
        val rows = mutableListOf<String>()
        val controller = CalendarSchedulingConversation(this, { _, _ -> CalendarPreparedInput(draft, "") }, store,
            CalendarMessagePorts({ _, _, _ -> }, { _, text -> rows += text }))
        controller.open(7, "カレンダーに登録して", emptyList())
        advanceUntilIdle()
        controller.loadCalendars()
        advanceUntilIdle()
        controller.save(draft, calendar.id)
        advanceUntilIdle()
        assertNull(controller.receipt)
        assertNotNull(controller.pending)
        assertTrue(controller.failure.orEmpty().contains("結果を確認できません"))
        assertTrue(rows.none { "保存しました" in it })
    }

    @Test fun navigatingAwayBeforePreparationDropsLateInputWithoutSavingAnything() = runTest {
        val gate = CompletableDeferred<Unit>()
        val store = Store(calendar)
        val controller = CalendarSchedulingConversation(this, { _, _ -> gate.await(); CalendarPreparedInput(draft, "") }, store,
            CalendarMessagePorts({ _, _, _ -> error("Closed input must not be recorded") }, { _, _ -> error("Closed input must not be recorded") }))
        controller.open(7, "カレンダーに登録して", emptyList())
        runCurrent()
        controller.close()
        gate.complete(Unit)
        advanceUntilIdle()
        assertNull(controller.pending)
        assertEquals(0, store.writes)
        assertFalse(controller.open(8, "カレンダーに登録して", emptyList()))
    }

    @Test fun aStartedSaveRecordsItsVerifiedResultInTheOriginalChatAfterNavigationCancelsTheUiScope() = runTest {
        val uiScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<Unit>()
        val store = Store(calendar).apply { this.gate = gate }
        val rows = mutableListOf<Pair<Int, String>>()
        val controller = CalendarSchedulingConversation(uiScope, { _, _ -> CalendarPreparedInput(draft, "") }, store,
            CalendarMessagePorts({ _, _, _ -> }, { id, text -> rows += id to text }))
        controller.open(7, "カレンダーに登録して", emptyList())
        advanceUntilIdle()
        controller.loadCalendars()
        advanceUntilIdle()
        controller.save(draft, calendar.id)
        runCurrent()
        assertEquals(1, store.writes)
        controller.close()
        uiScope.cancel()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(7, rows.last().first)
        assertTrue(rows.last().second.contains("予定を保存しました"))
    }

    @Test fun failingToWriteChatHistoryDoesNotTurnASuccessfulCalendarCommitIntoAFakeFailure() = runTest {
        val store = Store(calendar)
        var confirmed = false
        val controller = CalendarSchedulingConversation(this, { _, _ -> CalendarPreparedInput(draft, "") }, store,
            CalendarMessagePorts({ _, _, _ -> }, { _, _ -> if (confirmed) error("History unavailable") }))
        controller.open(7, "カレンダーに登録して", emptyList())
        advanceUntilIdle()
        controller.loadCalendars()
        advanceUntilIdle()
        confirmed = true
        controller.save(draft, calendar.id)
        advanceUntilIdle()
        assertNotNull(controller.receipt)
        assertTrue(controller.failure.orEmpty().startsWith("予定は保存しましたが"))
        assertEquals(1, store.writes)
    }

    @Test fun registrationSpeaksOnceOnlyAfterTheProviderVerifiesTheSave() = runTest {
        val store = Store(calendar)
        val spoken = mutableListOf<String>()
        val controller = CalendarSchedulingConversation(this, { _, _ -> CalendarPreparedInput(draft, "") }, store,
            CalendarMessagePorts({ _, _, _ -> }, { _, _ -> }, { _, _, speech -> spoken += speech }))
        controller.open(7, "カレンダーに登録して", emptyList())
        advanceUntilIdle()
        controller.loadCalendars()
        advanceUntilIdle()
        assertTrue(spoken.isEmpty())
        store.fail = true
        controller.save(draft, calendar.id)
        advanceUntilIdle()
        assertTrue(spoken.isEmpty())
        store.fail = false
        controller.save(draft, calendar.id)
        advanceUntilIdle()
        assertEquals(1, spoken.size)
        assertTrue(spoken.single().contains("9時30分から10時30分まで、予定"))
        assertFalse(spoken.single().contains("診察"))
    }
}
