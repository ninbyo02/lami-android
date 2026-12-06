package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.content.ContentValues
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.skills.calendar.AndroidGoogleCalendarStore
import io.github.ninbyo02.lami.skills.calendar.CalendarAppointmentDraft
import io.github.ninbyo02.lami.skills.calendar.CalendarQuery
import io.github.ninbyo02.lami.skills.calendar.calendarAppointmentDraft
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in real provider test, restricted to an emulator and its own disposable calendar. */
@RunWith(AndroidJUnit4::class)
class GoogleCalendarProviderInstrumentedTest {
    @get:Rule val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

    @Test fun verifiedWriteAndRetryUseTheRealAndroidProvider() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("calendarProviderSandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        // Let the provider initialize before seeding a disposable, unauthenticated account.
        val store = AndroidGoogleCalendarStore(context)
        store.calendars()
        val account = "lami-calendar-test-${UUID.randomUUID()}@example.invalid"
        val syncUri = Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, account)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, "com.google").build()
        val inserted = requireNotNull(resolver.insert(syncUri, ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, account)
            put(Calendars.ACCOUNT_TYPE, "com.google")
            put(Calendars.NAME, "LAMI calendar sandbox")
            put(Calendars.CALENDAR_DISPLAY_NAME, "LAMI calendar sandbox")
            put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
            put(Calendars.OWNER_ACCOUNT, account)
            put(Calendars.CALENDAR_TIME_ZONE, "Asia/Tokyo")
            put(Calendars.SYNC_EVENTS, 1)
            put(Calendars.VISIBLE, 1)
        }))
        val id = requireNotNull(inserted.lastPathSegment).toLong()
        try {
            val offered = store.calendars()
            val raw = resolver.query(inserted, arrayOf(Calendars._ID, Calendars.ACCOUNT_NAME, Calendars.ACCOUNT_TYPE,
                Calendars.CALENDAR_ACCESS_LEVEL, Calendars.SYNC_EVENTS), null, null, null).use { cursor ->
                if (cursor == null) "null" else android.database.DatabaseUtils.dumpCursorToString(cursor)
            }
            assertTrue("Fixture calendar $id: $raw; offered: $offered", offered.any { it.id == id && it.account == account })
            val event = CalendarAppointmentDraft("テスト診察", "2026-12-19", "09:30", "2026-12-19", "10:30", "Asia/Tokyo",
                "テスト用医院", "担当医師: テスト医師\n受付場所: 19階").event()
            val saved = store.save(id, event)
            assertFalse(saved.alreadyExists)
            assertEquals(event, saved.event)
            val retry = store.save(id, event)
            assertTrue(retry.alreadyExists)
            assertEquals(saved.uri, retry.uri)
            resolver.query(Events.CONTENT_URI, arrayOf(Events._ID), "${Events.CALENDAR_ID}=? AND ${Events.DELETED}=0", arrayOf(id.toString()), null).use {
                assertEquals(1, requireNotNull(it).count)
            }
            val day = CalendarQuery(LocalDate.parse("2026-12-19"), LocalDate.parse("2026-12-20"), ZoneId.of("Asia/Tokyo"))
            val agenda = store.read(day)
            assertEquals(event.title, agenda.entries.single { it.eventId == requireNotNull(saved.uri.lastPathSegment).toLong() }.title)
            // A recurring event starts a week earlier; its December 19 occurrence must still appear.
            val recurring = requireNotNull(resolver.insert(Events.CONTENT_URI, ContentValues().apply {
                put(Events.CALENDAR_ID, id); put(Events.TITLE, "毎週の診察")
                put(Events.DTSTART, Instant.parse("2026-12-12T00:30:00Z").toEpochMilli())
                put(Events.DURATION, "PT3600S"); put(Events.EVENT_TIMEZONE, "Asia/Tokyo")
                put(Events.RRULE, "FREQ=WEEKLY;COUNT=3"); put(Events.ALL_DAY, 0)
            }))
            val allDay = requireNotNull(resolver.insert(Events.CONTENT_URI, ContentValues().apply {
                put(Events.CALENDAR_ID, id); put(Events.TITLE, "終日の予定")
                put(Events.DTSTART, Instant.parse("2026-12-19T00:00:00Z").toEpochMilli())
                put(Events.DTEND, Instant.parse("2026-12-20T00:00:00Z").toEpochMilli())
                put(Events.EVENT_TIMEZONE, "UTC"); put(Events.ALL_DAY, 1)
            }))
            val actual = store.read(day).entries.filter { it.calendar.id == id }
            val recurringId = requireNotNull(recurring.lastPathSegment).toLong()
            val allDayId = requireNotNull(allDay.lastPathSegment).toLong()
            assertEquals(3, actual.size)
            assertEquals(event.startMillis, actual.single { it.eventId == recurringId }.beginMillis)
            assertTrue(actual.single { it.eventId == allDayId }.allDay)
            val followingDay = CalendarQuery(day.endExclusive, day.endExclusive.plusDays(1), day.zone)
            assertTrue(store.read(followingDay).entries.none { it.eventId == allDayId })
        } finally {
            resolver.delete(syncUri.buildUpon().appendPath(id.toString()).build(), null, null)
        }
    }

    @Test fun travelTimeIsAddedBeforeTheExistingAppointmentWithoutChangingOrDuplicatingIt() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("calendarProviderSandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sandbox = CalendarProviderTestSandbox.create(context)
        try {
            val clinic = CalendarAppointmentDraft("診察", "2026-12-19", "09:30", "2026-12-19", "10:30", "Asia/Tokyo",
                "テスト医院", "受付場所:19階総合受付").event()
            val savedClinic = sandbox.store.save(sandbox.id, clinic)
            val clock = Clock.fixed(Instant.parse("2026-12-05T04:39:00Z"), ZoneId.of("Asia/Tokyo"))
            val travel = calendarAppointmentDraft("8時45分から9時30分まで移動時間を入れてください。19日。", clock = clock).event()
            val savedTravel = sandbox.store.save(sandbox.id, travel)
            val retry = sandbox.store.save(sandbox.id, travel)
            assertTrue(retry.alreadyExists)
            assertEquals(savedTravel.uri, retry.uri)
            val entries = sandbox.store.read(CalendarQuery(LocalDate.parse("2026-12-19"), LocalDate.parse("2026-12-20"), clock.zone))
                .entries.filter { it.calendar.id == sandbox.id }
            assertEquals(2, entries.size)
            assertEquals("移動時間", entries[0].title)
            assertEquals("診察", entries[1].title)
            assertEquals(45L, Duration.ofMillis(entries[0].endMillis - entries[0].beginMillis).toMinutes())
            assertEquals(entries[0].endMillis, entries[1].beginMillis)
            assertEquals(clinic.title, entries[1].title)
            assertEquals(clinic.startMillis, entries[1].beginMillis)
            assertEquals(clinic.endMillis, entries[1].endMillis)
            assertEquals(clinic.location, entries[1].location)
            assertEquals(clinic.description, entries[1].description)
            assertEquals(requireNotNull(savedClinic.uri.lastPathSegment).toLong(), entries[1].eventId)
        } finally { sandbox.close() }
    }

    @Test fun aVerifiedSavePublishesTheEventAndDayViewAndRequestsImmediateAccountSync() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("calendarProviderSandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sandbox = CalendarProviderTestSandbox.create(context)
        val resolver = context.contentResolver
        val changes = ConcurrentHashMap.newKeySet<Uri>()
        val refreshed = CountDownLatch(2)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                if (uri in setOf(Events.CONTENT_URI, Instances.CONTENT_URI) && changes.add(requireNotNull(uri))) refreshed.countDown()
            }
        }
        resolver.registerContentObserver(Events.CONTENT_URI, false, observer)
        resolver.registerContentObserver(Instances.CONTENT_URI, false, observer)
        try {
            var syncRequests = 0
            val store = AndroidGoogleCalendarStore(context) { selected, authority, extras ->
                // This disposable account is not shared through AccountManager.
                assertNull(selected)
                assertEquals(CalendarContract.AUTHORITY, authority)
                assertTrue(extras.getBoolean(android.content.ContentResolver.SYNC_EXTRAS_MANUAL))
                assertTrue(extras.getBoolean(android.content.ContentResolver.SYNC_EXTRAS_EXPEDITED))
                syncRequests++
            }
            val event = CalendarAppointmentDraft("表示更新テスト", "2026-12-19", "08:45", "2026-12-19", "09:30", "Asia/Tokyo").event()
            val saved = store.save(sandbox.id, event)
            assertTrue(saved.syncRequested)
            assertTrue("Both event details and day views must be notified", refreshed.await(5, TimeUnit.SECONDS))
            val day = CalendarQuery(LocalDate.parse("2026-12-19"), LocalDate.parse("2026-12-20"), ZoneId.of("Asia/Tokyo"))
            val immediate = store.read(day).entries.single { it.calendar.id == sandbox.id }
            assertEquals(requireNotNull(saved.uri.lastPathSegment).toLong(), immediate.eventId)
            assertEquals(event.title, immediate.title)
            val retry = store.save(sandbox.id, event)
            assertEquals(saved.uri, retry.uri)
            assertTrue(retry.alreadyExists)
            assertEquals(2, syncRequests)
            assertEquals(1, store.read(day).entries.count { it.calendar.id == sandbox.id })
        } finally {
            resolver.unregisterContentObserver(observer)
            sandbox.close()
        }
    }
}
