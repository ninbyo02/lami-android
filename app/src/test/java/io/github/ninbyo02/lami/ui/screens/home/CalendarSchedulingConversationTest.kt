package io.github.ninbyo02.lami.ui.screens.home

import android.net.Uri
import io.github.ninbyo02.lami.skills.calendar.CalendarAppointmentDraft
import io.github.ninbyo02.lami.skills.calendar.CalendarEvent
import io.github.ninbyo02.lami.skills.calendar.CalendarPreparedInput
import io.github.ninbyo02.lami.skills.calendar.CalendarSaveReceipt
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendar
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendarStore
import java.io.File
import java.net.URI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class CalendarSchedulingConversationTest {
    @get:Rule val files = TemporaryFolder()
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

    private class ImageFixture(val input: CalendarPreparedInput, val source: File, val preview: File, val history: File)

    private fun prepareImage(): ImageFixture {
        val source = files.newFile("ocr.png").apply { writeText("lossless source") }
        val preview = files.newFile("preview.png").apply { writeText("review image") }
        val history = files.newFolder("chat_attachments")
        return ImageFixture(CalendarPreparedInput(draft, "", listOf(source), history, preview), source, preview, history)
    }

    private suspend fun awaitState(condition: () -> Boolean) {
        withTimeout(5_000) {
            while (!condition()) delay(5)
        }
    }

    @Test fun registeringAfterAFailedSaveReleasesThePreviewAndKeepsTheHistoryImage() = runBlocking {
        val image = prepareImage()
        val store = Store(calendar).apply { fail = true }
        val recorded = mutableListOf<String>()
        val controller = CalendarSchedulingConversation(this, { _, _ -> image.input }, store,
            CalendarMessagePorts({ _, _, attachments -> recorded += attachments }, { _, _ -> }))
        assertTrue(controller.open(7, "カレンダーに登録して", emptyList()))
        awaitState { controller.pending != null }
        val durable = File(URI(recorded.single()))
        assertEquals(image.history, durable.parentFile)
        assertEquals("lossless source", durable.readText())
        assertFalse(image.source.exists())
        assertTrue(image.preview.isFile)
        controller.loadCalendars()
        awaitState { controller.calendars.isNotEmpty() }
        controller.save(draft, calendar.id)
        awaitState { !controller.saving }
        assertNotNull(controller.failure)
        assertNotNull(controller.pending)
        assertTrue(image.preview.isFile)
        store.fail = false
        controller.save(draft, calendar.id)
        awaitState { controller.receipt != null && !controller.saving }
        assertFalse(image.preview.exists())
        controller.dismiss()
        assertTrue(durable.isFile)
    }

    @Test fun dismissingTheReviewDeletesOnlyItsTemporaryImages() = runBlocking {
        val image = prepareImage()
        val unrelated = files.newFile("unrelated.png")
        val store = Store(calendar)
        val controller = CalendarSchedulingConversation(this, { _, _ -> image.input }, store,
            CalendarMessagePorts({ _, _, _ -> }, { _, _ -> }))
        controller.open(7, "カレンダーに登録して", emptyList())
        awaitState { controller.pending != null }
        val durable = image.history.listFiles().orEmpty().single()
        controller.dismiss()
        assertFalse(controller.active)
        assertFalse(image.source.exists())
        assertFalse(image.preview.exists())
        assertTrue(durable.isFile)
        assertTrue(unrelated.isFile)
        assertEquals(0, store.writes)
    }

    @Test fun aFailedHistoryInsertReleasesBothThePreviewAndUncommittedAttachment() = runBlocking {
        val image = prepareImage()
        val controller = CalendarSchedulingConversation(this, { _, _ -> image.input }, Store(calendar),
            CalendarMessagePorts({ _, _, _ -> error("History unavailable") }, { _, _ -> }))
        controller.open(7, "カレンダーに登録して", emptyList())
        awaitState { !controller.preparing }
        assertNotNull(controller.failure)
        assertNull(controller.pending)
        assertFalse(image.source.exists())
        assertFalse(image.preview.exists())
        assertTrue(image.history.listFiles().orEmpty().isEmpty())
    }

    @Test fun failingToRecordTheAssistantPromptReleasesThePreviewButKeepsTheCommittedAttachment() = runBlocking {
        val image = prepareImage()
        val controller = CalendarSchedulingConversation(this, { _, _ -> image.input }, Store(calendar),
            CalendarMessagePorts({ _, _, _ -> }, { _, _ -> error("History unavailable") }))
        controller.open(7, "カレンダーに登録して", emptyList())
        awaitState { !controller.preparing }
        assertNotNull(controller.failure)
        assertNull(controller.pending)
        assertFalse(image.source.exists())
        assertFalse(image.preview.exists())
        assertEquals("lossless source", image.history.listFiles().orEmpty().single().readText())
    }

    @Test fun aPartialAttachmentMoveFailureReleasesAlreadyMovedImages() = runBlocking {
        val first = files.newFile("first.png")
        val missing = File(files.root, "missing.png")
        val preview = files.newFile("preview.png")
        val history = files.newFolder("chat_attachments")
        val input = CalendarPreparedInput(draft, "", listOf(first, missing), history, preview)
        var recorded = false
        val controller = CalendarSchedulingConversation(this, { _, _ -> input }, Store(calendar),
            CalendarMessagePorts({ _, _, _ -> recorded = true }, { _, _ -> }))
        controller.open(7, "カレンダーに登録して", emptyList())
        awaitState { !controller.preparing }
        assertNotNull(controller.failure)
        assertFalse(recorded)
        assertFalse(first.exists())
        assertFalse(preview.exists())
        assertTrue(history.listFiles().orEmpty().isEmpty())
    }

    @Test fun cancellingBeforeHistoryRecordingReleasesEvenALatePreparationResult() = runBlocking {
        val image = prepareImage()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var recorded = false
        val controller = CalendarSchedulingConversation(this, { _, _ ->
            withContext(NonCancellable) {
                started.complete(Unit)
                finish.await()
                image.input
            }
        }, Store(calendar), CalendarMessagePorts({ _, _, _ -> recorded = true }, { _, _ -> }))
        controller.open(7, "カレンダーに登録して", emptyList())
        try {
            withTimeout(5_000) { started.await() }
            controller.dismiss()
        } finally {
            finish.complete(Unit)
        }
        awaitState { !image.preview.exists() }
        assertFalse(recorded)
        assertFalse(image.source.exists())
        assertTrue(image.history.listFiles().orEmpty().isEmpty())
        assertNull(controller.pending)
    }

    @Test fun cancellingDuringHistoryInsertPreservesTheAttachmentWhenTheInsertCommits() = runBlocking {
        val image = prepareImage()
        val started = CompletableDeferred<List<String>>()
        val finish = CompletableDeferred<Unit>()
        var assistantRecorded = false
        val controller = CalendarSchedulingConversation(this, { _, _ -> image.input }, Store(calendar),
            CalendarMessagePorts({ _, _, attachments ->
                started.complete(attachments)
                finish.await()
            }, { _, _ -> assistantRecorded = true }))
        controller.open(7, "カレンダーに登録して", emptyList())
        val durable = try {
            val attachments = withTimeout(5_000) { started.await() }
            controller.close()
            File(URI(attachments.single()))
        } finally {
            finish.complete(Unit)
        }
        awaitState { !image.preview.exists() }
        assertTrue(durable.isFile)
        assertFalse(image.source.exists())
        assertFalse(assistantRecorded)
        assertNull(controller.pending)
    }

    @Test fun closingWhileSavingReleasesTheReviewImagesBeforeTheProviderReturns() = runBlocking {
        val image = prepareImage()
        val gate = CompletableDeferred<Unit>()
        val store = Store(calendar).apply { this.gate = gate }
        val results = mutableListOf<String>()
        val controller = CalendarSchedulingConversation(this, { _, _ -> image.input }, store,
            CalendarMessagePorts({ _, _, _ -> }, { _, text -> results += text }))
        controller.open(7, "カレンダーに登録して", emptyList())
        awaitState { controller.pending != null }
        controller.loadCalendars()
        awaitState { controller.calendars.isNotEmpty() }
        controller.save(draft, calendar.id)
        try {
            awaitState { store.writes == 1 }
            controller.close()
            assertFalse(image.preview.exists())
            assertNull(controller.pending)
        } finally {
            gate.complete(Unit)
        }
        awaitState { !controller.saving }
        assertTrue(results.last().contains("予定を保存しました"))
        assertEquals("lossless source", image.history.listFiles().orEmpty().single().readText())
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
