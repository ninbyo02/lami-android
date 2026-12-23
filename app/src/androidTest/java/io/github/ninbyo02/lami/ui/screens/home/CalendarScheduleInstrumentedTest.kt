package io.github.ninbyo02.lami.ui.screens.home

import android.net.Uri
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.skills.calendar.CalendarAppointmentDraft
import io.github.ninbyo02.lami.skills.calendar.CalendarEvent
import io.github.ninbyo02.lami.skills.calendar.CalendarPreparedInput
import io.github.ninbyo02.lami.skills.calendar.CalendarSaveReceipt
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendar
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendarStore
import io.github.ninbyo02.lami.skills.calendar.CalendarImageReader
import io.github.ninbyo02.lami.skills.calendar.calendarAppointmentDraft
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.URI
import java.time.Duration
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.Assume.assumeNotNull

@RunWith(AndroidJUnit4::class)
class CalendarScheduleInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var conversation: CalendarSchedulingConversation
    private val draft = CalendarAppointmentDraft("診察", "2026-12-19", "09:30", "2026-12-19", "10:30", "Asia/Tokyo")
    private var writes = 0
    private var saved: CalendarEvent? = null
    private val store = object : GoogleCalendarStore {
        val calendar = GoogleCalendar(1, "テスト用カレンダー", "calendar@example.invalid")
        override suspend fun calendars() = listOf(calendar)
        override suspend fun save(calendarId: Long, event: CalendarEvent): CalendarSaveReceipt {
            writes++
            saved = event
            return CalendarSaveReceipt(Uri.parse("content://com.android.calendar/events/1"), calendar, event, false)
        }
    }

    private fun show(input: CalendarPreparedInput = CalendarPreparedInput(draft, "")) {
        compose.setContent {
            val scope = rememberCoroutineScope()
            conversation = remember { CalendarSchedulingConversation(scope, { _, _ -> input }, store,
                CalendarMessagePorts({ _, _, _ -> }, { _, _ -> })) }
            MaterialTheme { CalendarScheduleDialog(conversation) }
        }
        compose.runOnIdle { conversation.open(7, "この予約をスケジュールして", emptyList()) }
        compose.waitUntil(5000) { conversation.pending != null }
        compose.runOnIdle { conversation.loadCalendars() }
        compose.waitUntil(5000) { conversation.calendars.isNotEmpty() }
        compose.waitForIdle()
    }

    @Test fun reviewRequiresRegisterAndSavesTheEditedFields() {
        show()
        assertEquals(0, writes)
        InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { bitmap ->
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            File(context.filesDir, "calendar-review-test.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        compose.onNodeWithTag("calendar-title").performScrollTo().performTextReplacement("診察（確認済み）")
        compose.onNodeWithTag("calendar-save").performClick()
        compose.waitUntil(5000) { conversation.receipt != null }
        assertEquals(1, writes)
        assertEquals("診察（確認済み）", saved?.title)
        assertEquals(draft.event().startMillis, saved?.startMillis)
        compose.onNodeWithText("閉じる").performClick()
        compose.runOnIdle { assertFalse(conversation.active) }
    }

    @Test fun cancelLeavesTheCalendarUntouched() {
        show()
        compose.onNodeWithText("キャンセル").performClick()
        compose.runOnIdle { assertFalse(conversation.active) }
        assertEquals(0, writes)
    }

    @Test fun registeringASyntheticClinicReviewReleasesThePreviewAndKeepsTheHistoryImage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val image = createCalendarComposerTestImage(context, "さくらクリニック")
        val input = try {
            runBlocking { CalendarImageReader(context).prepare("カレンダーに登録して", listOf(image)) }
        } catch (failure: Throwable) {
            context.contentResolver.delete(image, null, null)
            throw failure
        }
        try {
            val temporarySource = File(URI(input.imageUris.single()))
            val preview = File(URI(requireNotNull(input.facilityPreviewUri)))
            show(input)
            val attachment = File(URI(input.imageUris.single()))
            assertFalse(temporarySource.exists())
            assertTrue(attachment.isFile)
            compose.onNodeWithTag("calendar-facility-preview").assertIsDisplayed()
            compose.onNodeWithTag("calendar-facility-name").performScrollTo().performTextReplacement("さくらクリニック")
            compose.onNodeWithTag("calendar-facility-confirm").performScrollTo().performClick()
            compose.onNodeWithTag("calendar-save").performClick()
            compose.waitUntil(5_000) { conversation.receipt != null && !conversation.saving }
            assertEquals(1, writes)
            assertEquals("さくらクリニック", saved?.location)
            assertFalse(preview.exists())
            assertTrue(attachment.isFile)
        } finally {
            if (::conversation.isInitialized) compose.runOnIdle { conversation.close() }
            input.releaseImages()
            // This test substitutes the history writer, so its recorded attachment is test-owned.
            input.imageUris.forEach { File(URI(it)).delete() }
            context.contentResolver.delete(image, null, null)
        }
    }

    @Test fun invalidEditedTimeKeepsTheDialogOpenWithoutAWrite() {
        show()
        compose.onNodeWithTag("calendar-end-time").performScrollTo().performTextReplacement("09:00")
        compose.onNodeWithTag("calendar-save").performClick()
        compose.runOnIdle { assertNotNull(conversation.pending); assertNotNull(conversation.failure) }
        assertEquals(0, writes)
    }

    @Test fun theReportedTravelTextSavesOne45MinuteBlockWithoutAPlace() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val input = runBlocking { CalendarImageReader(context).prepare("8時45分から9時30分まで移動時間を入れてください。19日。", emptyList()) }
        show(input)
        compose.onNodeWithTag("calendar-title").assertTextContains("移動時間")
        compose.onNodeWithTag("calendar-start-time").performScrollTo().assertTextContains("08:45")
        compose.onNodeWithTag("calendar-end-time").performScrollTo().assertTextContains("09:30")
        compose.onNodeWithTag("calendar-save").assertIsEnabled().performClick()
        compose.waitUntil(5000) { conversation.receipt != null }
        val event = requireNotNull(saved)
        assertEquals("移動時間", event.title)
        assertEquals("", event.location)
        assertEquals(45L, Duration.ofMillis(event.endMillis - event.startMillis).toMinutes())
        assertEquals(1, writes)
        compose.onNodeWithText("閉じる").performClick()
    }

    @Test fun suppliedImageNameIsShownWithItsSourceAndCannotBeSavedBeforeReview() {
        val path = InstrumentationRegistry.getArguments().getString("calendarImagePath")
        assumeNotNull(path)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val input = runBlocking { CalendarImageReader(context).prepare("カレンダーに登録して", listOf(Uri.fromFile(File(requireNotNull(path))))) }
        show(input)
        compose.onNodeWithTag("calendar-facility-preview").assertIsDisplayed()
        compose.onNodeWithTag("calendar-save").assertIsNotEnabled()
        InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { bitmap ->
            File(context.getExternalFilesDir(null), "calendar-facility-review.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            bitmap.recycle()
        }
        assertEquals(0, writes)
        // A magnified logo may be read as a prefix character. A disagreement
        // must stay blank until the source's exact name is deliberately chosen.
        if (input.draft.facilityName.isEmpty()) {
            compose.onNodeWithText("お茶の水・井上眼科クリニック").performScrollTo().performClick()
            compose.onNodeWithTag("calendar-save").assertIsNotEnabled()
        }
        compose.onNodeWithTag("calendar-facility-confirm").performScrollTo().performClick()
        compose.onNodeWithTag("calendar-save").assertIsEnabled()
        compose.onNodeWithTag("calendar-save").performClick()
        compose.waitUntil(5000) { conversation.receipt != null }
        assertEquals(1, writes)
        assertEquals("診察（お茶の水・井上眼科クリニック）", saved?.title)
        assertEquals("お茶の水・井上眼科クリニック", saved?.location)
        assertEquals("2026-12-19", input.draft.startDate)
        assertEquals(input.draft.withFacilityName("お茶の水・井上眼科クリニック").copy(facilityNameConfirmed = true).event().startMillis, saved?.startMillis)
    }

    @Test fun editingTheFacilityUpdatesBothSavedFieldsAndRequiresAnotherConfirmation() {
        val source = calendarAppointmentDraft("カレンダーに登録して",
            "お茶の水·井上眼科料クリニック\n2026年12月19日 09:30〜10:30")
            .copy(facilityReviewRequired = true, facilityNameConfirmed = false)
        show(CalendarPreparedInput(source, "元画像の名称"))
        compose.onNodeWithTag("calendar-save").assertIsNotEnabled()
        compose.onNodeWithTag("calendar-facility-confirm").performScrollTo().performClick()
        compose.onNodeWithTag("calendar-facility-name").performScrollTo().performTextReplacement("サンプル眼科医院")
        compose.onNodeWithTag("calendar-save").assertIsNotEnabled()
        assertEquals(0, writes)
        compose.onNodeWithTag("calendar-facility-confirm").performScrollTo().performClick()
        compose.onNodeWithTag("calendar-save").performClick()
        compose.waitUntil(5000) { conversation.receipt != null }
        assertEquals("診察（サンプル眼科医院）", saved?.title)
        assertEquals("サンプル眼科医院", saved?.location)
        assertEquals(1, writes)
    }
}
