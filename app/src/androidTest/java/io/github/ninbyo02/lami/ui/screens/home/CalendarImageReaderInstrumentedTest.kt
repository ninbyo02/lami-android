package io.github.ninbyo02.lami.ui.screens.home

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.skills.BundledAgentSkills
import io.github.ninbyo02.lami.skills.calendar.CalendarImageReader
import io.github.ninbyo02.lami.skills.calendar.calendarAppointmentDraft
import io.github.ninbyo02.lami.util.ChatAttachmentImagePreparer
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CalendarImageReaderInstrumentedTest {
    @Test fun packagedCalendarSkillCanReadItsAndroidContract() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val skills = BundledAgentSkills(context)
        assertEquals("google-calendar", skills.load("google-calendar").name)
        assertTrue(skills.readReference("google-calendar", "references/android.md").contains("CalendarContract.Events"))
    }

    /** The medical screenshot is supplied privately on the emulator, never committed as an asset. */
    @Test fun suppliedReservationScreenshotProvidesTheExactFacilityCandidateAndRequiresReview() = runBlocking {
        val path = InstrumentationRegistry.getArguments().getString("calendarImagePath")
        assumeNotNull(path)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val input = CalendarImageReader(context).prepare("カレンダーに登録して", listOf(Uri.fromFile(File(requireNotNull(path)))))
        try {
            input.prepareHistoryAttachments()
            assertTrue(input.imageUris.single().endsWith(".png"))
            val original = ChatAttachmentImagePreparer.decodeScaled(context, Uri.fromFile(File(path)), 2400)
            val durable = ChatAttachmentImagePreparer.decodeScaled(context, Uri.parse(input.imageUris.single()), 2400)
            try { assertTrue("The OCR source must retain the original pixels", original.sameAs(durable)) }
            finally { original.recycle(); durable.recycle() }
            val name = "お茶の水・井上眼科クリニック"
            assertTrue(input.draft.facilityCandidates.toString(), name in input.draft.facilityCandidates)
            if (input.draft.facilityName.isNotEmpty()) {
                assertEquals(name, input.draft.facilityName)
                assertEquals("診察（$name）", input.draft.title)
                assertEquals(name, input.draft.location)
            } else {
                assertTrue(input.draft.facilityCandidates.size > 1)
                assertEquals("", input.draft.location)
            }
            assertTrue(input.draft.facilityReviewRequired)
            assertFalse(input.draft.facilityNameConfirmed)
            assertNotNull(input.facilityPreviewUri)
            assertTrue(File(requireNotNull(Uri.parse(input.facilityPreviewUri).path)).isFile)
            try { input.draft.event(); fail("The source name must be reviewed") } catch (_: IllegalArgumentException) { }
            val event = input.draft.withFacilityName(name).copy(facilityNameConfirmed = true).event()
            assertEquals("診察（$name）", event.title)
            assertEquals(name, event.location)
            assertEquals(Instant.parse("2026-12-19T00:30:00Z").toEpochMilli(), event.startMillis)
            File(context.filesDir, "calendar-facility-ocr-verification.txt").writeText("${input.draft}\npreview=${input.facilityPreviewUri}\n\n${input.source}")
        } finally {
            input.releaseImages()
        }
    }

    @Test fun suppliedReservationScreenshotHasTheReportedDateAndTime() = runBlocking {
        val path = InstrumentationRegistry.getArguments().getString("calendarImagePath")
        assumeNotNull(path)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val text = CalendarImageReader(context).read(Uri.fromFile(File(requireNotNull(path))))
        val clock = Clock.fixed(Instant.parse("2026-12-04T12:00:00Z"), ZoneId.of("Asia/Tokyo"))
        val draft = calendarAppointmentDraft("予約したのでスケジュールして下さい。", text, clock)
        File(context.filesDir, "calendar-ocr-verification.txt").writeText("$draft\n\n$text")
        assertEquals("2026-12-19", draft.startDate)
        assertEquals("09:30", draft.startTime)
        assertEquals("10:30", draft.endTime)
        assertEquals("お茶の水・井上眼科クリニック", draft.location)
        assertFalse(draft.location.contains("医療機関名"))
        assertEquals("診察（お茶の水・井上眼科クリニック）", draft.title)
        assertTrue(draft.description.contains("受付場所"))
        assertEquals(Instant.parse("2026-12-19T00:30:00Z").toEpochMilli(), draft.event().startMillis)
    }
}
