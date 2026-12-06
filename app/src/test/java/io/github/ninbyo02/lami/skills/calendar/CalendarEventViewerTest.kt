package io.github.ninbyo02.lami.skills.calendar

import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class CalendarEventViewerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val receipt = CalendarSaveReceipt(Uri.parse("content://com.android.calendar/events/198"),
        GoogleCalendar(3, "予定", "calendar@example.invalid"),
        CalendarEvent("診察", 1_797_640_200_000L, 1_797_643_800_000L, "Asia/Tokyo", "医院", "受付:19階"), false)

    @Test fun theFirstLaunchExplicitlyTargetsGoogleCalendarWithTheSavedUriTypeAndExactInterval() = runBlocking {
        val attempts = mutableListOf<Intent>()
        assertEquals(CalendarEventView.EVENT, openSavedCalendarEvent(context, receipt) { attempts += it })
        val intent = attempts.single()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("com.google.android.calendar", intent.`package`)
        assertEquals(receipt.uri, intent.data)
        assertEquals("vnd.android.cursor.item/event", intent.type)
        assertEquals(receipt.event.startMillis, intent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1))
        assertEquals(receipt.event.endMillis, intent.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, -1))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(intent.flags and Intent.FLAG_INCLUDE_STOPPED_PACKAGES != 0)
    }

    @Test fun aFirstLaunchSecurityRejectionAutomaticallyTriesTheAvailableCalendarHandler() = runBlocking {
        val attempts = mutableListOf<Intent>()
        val result = openSavedCalendarEvent(context, receipt) {
            attempts += it
            if (attempts.size == 1) throw SecurityException("First handler refused")
        }
        assertEquals(CalendarEventView.EVENT, result)
        assertEquals(2, attempts.size)
        assertNull(attempts.last().`package`)
        assertEquals(receipt.uri, attempts.last().data)
        assertEquals("vnd.android.cursor.item/event", attempts.last().type)
    }

    @Test fun anotherCalendarCanOpenTheEventWhenGoogleCalendarIsNotInstalled() = runBlocking {
        val attempts = mutableListOf<Intent>()
        val result = openSavedCalendarEvent(context, receipt) {
            attempts += it
            if (it.`package` != null) throw ActivityNotFoundException()
        }
        assertEquals(CalendarEventView.EVENT, result)
        assertEquals(2, attempts.size)
    }

    @Test fun rejectedEventDetailsOpenTheSavedDateWithoutCreatingAnEvent() = runBlocking {
        val attempts = mutableListOf<Intent>()
        val result = openSavedCalendarEvent(context, receipt) {
            attempts += it
            if (it.type == "vnd.android.cursor.item/event") throw SecurityException("Event view refused")
        }
        assertEquals(CalendarEventView.DAY, result)
        assertEquals(3, attempts.size)
        assertEquals("time/epoch", attempts.last().type)
        assertEquals("content://com.android.calendar/time/${receipt.event.startMillis}", attempts.last().dataString)
        assertTrue(attempts.all { it.action == Intent.ACTION_VIEW })
        assertEquals(198L, ContentUris.parseId(receipt.uri))
    }

    @Test fun missingHandlersAreReportedOnlyAfterBothEventAndDateAlternativesAreTried() = runBlocking {
        var attempts = 0
        try {
            openSavedCalendarEvent(context, receipt) { attempts++; throw ActivityNotFoundException() }
            fail("No installed handler must be reported")
        } catch (_: ActivityNotFoundException) { }
        assertEquals(4, attempts)
    }

    @Test fun anAcceptedFirstLaunchWithoutAnActualTransitionAutomaticallyTriesTheNextHandler() = runBlocking {
        val attempts = mutableListOf<Intent>()
        var transitions = 0
        val result = openSavedCalendarEvent(context, receipt, awaitDeparture = { ++transitions > 1 }) { attempts += it }
        assertEquals(CalendarEventView.EVENT, result)
        assertEquals(2, attempts.size)
        assertEquals(receipt.uri, attempts.last().data)
    }

    @Test fun acceptedCallsThatNeverOpenTheCalendarCannotClaimASuccessfulView() = runBlocking {
        var attempts = 0
        try {
            openSavedCalendarEvent(context, receipt, awaitDeparture = { false }) { attempts++ }
            fail("An accepted call without a transition is not an opened event")
        } catch (_: CalendarEventOpenException) { }
        assertEquals(4, attempts)
    }
}
