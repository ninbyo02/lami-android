package io.github.ninbyo02.lami.skills.calendar

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import io.github.ninbyo02.lami.ui.screens.home.calendarSavedMessage
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class AndroidGoogleCalendarStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var provider: CalendarTestProvider
    private lateinit var store: AndroidGoogleCalendarStore
    private val syncRequests = mutableListOf<Triple<Account, String, Bundle>>()
    private val event = CalendarEvent("診察", Instant.parse("2026-12-19T00:30:00Z").toEpochMilli(),
        Instant.parse("2026-12-19T01:30:00Z").toEpochMilli(), "Asia/Tokyo", "サンプル医院", "受付: 19階")
    private val query = CalendarQuery(LocalDate.parse("2026-12-19"), LocalDate.parse("2026-12-20"), ZoneId.of("Asia/Tokyo"))

    @Before fun setup() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        shadowOf(AccountManager.get(app)).addAccount(Account("user1@example.invalid", "com.google"))
        provider = CalendarTestProvider()
        provider.onCreate()
        ShadowContentResolver.registerProviderInternal(CalendarContract.AUTHORITY, provider)
        provider.addCalendar(1, "com.google", Calendars.CAL_ACCESS_OWNER, 1)
        store = AndroidGoogleCalendarStore(app) { account, authority, extras ->
            syncRequests += Triple(account, authority, Bundle(extras))
        }
    }

    @Test fun onlyWritableSyncedGoogleCalendarsAreOffered() = runBlocking {
        provider.addCalendar(2, "com.google", Calendars.CAL_ACCESS_CONTRIBUTOR, 1)
        provider.addCalendar(3, "com.google", Calendars.CAL_ACCESS_READ, 1)
        provider.addCalendar(4, "com.google", Calendars.CAL_ACCESS_OWNER, 0)
        provider.addCalendar(5, "LOCAL", Calendars.CAL_ACCESS_OWNER, 1)
        provider.addCalendar(6, "com.exchange", Calendars.CAL_ACCESS_OWNER, 1)
        assertEquals(setOf(1L, 2L), store.calendars().map { it.id }.toSet())
        assertEquals(0, provider.inserts)
    }

    @Test fun savesExactUtcIntervalLocationMemoAndVerifiesThenDeduplicatesAcrossStoreInstances() = runBlocking {
        val saved = store.save(1, event)
        assertFalse(saved.alreadyExists)
        assertEquals(event, saved.event)
        assertEquals("content://com.android.calendar/events/1", saved.uri.toString())
        val retry = AndroidGoogleCalendarStore(app).save(1, event)
        assertTrue(retry.alreadyExists)
        assertEquals(saved.uri, retry.uri)
        assertEquals(1, provider.inserts)
        provider.addCalendar(2, "com.google", Calendars.CAL_ACCESS_OWNER, 1)
        assertFalse(store.save(2, event).alreadyExists)
        assertFalse(store.save(1, event.copy(location = "別の場所")).alreadyExists)
        assertEquals(3, provider.inserts)
    }

    @Test fun memoAndTimeZoneDistinguishEventsAndOnlyExactRetriesReportAlreadyRegistered() = runBlocking {
        val events = listOf(
            event,
            event.copy(description = "受付: 20階\nDoctor's note"),
            event.copy(timeZone = "UTC"),
        )
        val saved = events.map { store.save(1, it) }

        assertEquals(3, saved.map { it.uri }.distinct().size)
        for ((expected, receipt) in events.zip(saved)) {
            assertEquals(expected, receipt.event)
            assertFalse(receipt.alreadyExists)
            assertTrue(calendarSavedMessage(receipt).startsWith("端末のGoogleカレンダーに予定を保存しました。"))

            val retry = store.save(1, expected)
            assertEquals(expected, retry.event)
            assertEquals(receipt.uri, retry.uri)
            assertTrue(retry.alreadyExists)
            assertTrue(calendarSavedMessage(retry).startsWith("同じ予定が保存先のGoogleカレンダーに登録されています。"))
        }
        assertEquals(3, provider.inserts)
    }

    @Test fun emptyMemoAndLocationMatchOlderRowsStoredAsNull() = runBlocking {
        val withoutDetails = event.copy(description = "", location = "")
        val saved = store.save(1, withoutDetails)
        provider.db.execSQL("UPDATE events SET ${Events.DESCRIPTION}=NULL, ${Events.EVENT_LOCATION}=NULL")

        val retry = store.save(1, withoutDetails)
        assertTrue(retry.alreadyExists)
        assertEquals(saved.uri, retry.uri)
        assertEquals(withoutDetails, retry.event)
        assertEquals(1, provider.inserts)
    }

    @Test fun verifiedSavesAndRetriesRefreshObserversAndSyncOnlyTheSelectedVisibleAccount() = runBlocking {
        val selected = Account("user2@example.invalid", "com.google")
        shadowOf(AccountManager.get(app)).addAccount(selected)
        provider.addCalendar(2, "com.google", Calendars.CAL_ACCESS_OWNER, 1)

        val saved = store.save(2, event)
        val retry = store.save(2, event)
        assertTrue(saved.syncRequested)
        assertTrue(retry.syncRequested)
        assertEquals(1, provider.inserts)
        assertEquals(2, syncRequests.size)
        syncRequests.forEach { (account, authority, extras) ->
            assertEquals(selected, account)
            assertEquals(CalendarContract.AUTHORITY, authority)
            assertTrue(extras.getBoolean(android.content.ContentResolver.SYNC_EXTRAS_MANUAL))
            assertTrue(extras.getBoolean(android.content.ContentResolver.SYNC_EXTRAS_EXPEDITED))
        }
        val notified = shadowOf(app.contentResolver).notifiedUris.map { it.uri }.toSet()
        assertTrue(notified.containsAll(listOf(CalendarContract.CONTENT_URI, Events.CONTENT_URI, Instances.CONTENT_URI, saved.uri)))
    }

    @Test fun rejectedSyncDoesNotTurnAVerifiedSaveIntoFailureOrDuplicateItOnRetry() = runBlocking {
        val denied = AndroidGoogleCalendarStore(app) { _, _, _ -> throw SecurityException("Sync unavailable") }
        val saved = denied.save(1, event)
        assertEquals(event, saved.event)
        assertFalse(saved.syncRequested)
        val retry = denied.save(1, event)
        assertTrue(retry.alreadyExists)
        assertFalse(retry.syncRequested)
        assertEquals(saved.uri, retry.uri)
        assertEquals(1, provider.inserts)
    }

    @Test fun aHiddenAccountStillSavesAndRefreshesWithoutSyncingAnyAccount() = runBlocking {
        provider.addCalendar(2, "com.google", Calendars.CAL_ACCESS_OWNER, 1)

        val saved = store.save(2, event)
        assertEquals(event, saved.event)
        assertFalse(saved.syncRequested)
        val notified = shadowOf(app.contentResolver).notifiedUris.map { it.uri }.toSet()
        assertTrue(notified.containsAll(listOf(CalendarContract.CONTENT_URI, Events.CONTENT_URI, Instances.CONTENT_URI, saved.uri)))

        val retry = store.save(2, event)
        assertTrue(retry.alreadyExists)
        assertEquals(saved.uri, retry.uri)
        assertFalse(retry.syncRequested)
        assertTrue(syncRequests.isEmpty())
        assertEquals(1, provider.inserts)
    }

    @Test fun permissionDenialAndReadOnlyOrRemovedCalendarPreventAnyWrite() = runBlocking {
        store.calendars()
        shadowOf(app).denyPermissions(Manifest.permission.WRITE_CALENDAR)
        fails { store.save(1, event) }
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_CALENDAR)
        provider.db.execSQL("UPDATE calendars SET ${Calendars.CALENDAR_ACCESS_LEVEL}=${Calendars.CAL_ACCESS_READ} WHERE _id=1")
        fails { store.save(1, event) }
        fails { store.save(999, event) }
        assertEquals(0, provider.inserts)
        assertTrue(syncRequests.isEmpty())
    }

    @Test fun unverifiedInsertCannotClaimSuccessAndRetryFindsTheAlreadyCommittedEvent() = runBlocking {
        provider.hideEventReads = true
        fails { store.save(1, event) }
        assertEquals(1, provider.inserts)
        assertTrue(syncRequests.isEmpty())
        provider.hideEventReads = false
        val retry = store.save(1, event)
        assertTrue(retry.alreadyExists)
        assertEquals(1, provider.inserts)
        assertEquals(event, retry.event)
    }

    @Test fun failedDuplicateCheckPreventsInsertAndChangedSavedContentCannotClaimSuccess() = runBlocking {
        provider.failEventList = true
        fails { store.save(1, event) }
        assertEquals(0, provider.inserts)
        provider.failEventList = false
        provider.alterInsert = true
        fails { store.save(1, event) }
        assertEquals(1, provider.inserts)
    }

    @Test fun readingUsesOnlyReadPermissionAndIncludesReadOnlyGoogleCalendars() = runBlocking {
        provider.addCalendar(2, "com.google", Calendars.CAL_ACCESS_READ, 1)
        provider.addCalendar(3, "LOCAL", Calendars.CAL_ACCESS_OWNER, 1)
        provider.addCalendar(4, "com.google", Calendars.CAL_ACCESS_OWNER, 0)
        for (calendarId in 1L..4L) provider.addInstance(calendarId, calendarId, event.startMillis, event.endMillis)
        shadowOf(app).denyPermissions(Manifest.permission.WRITE_CALENDAR)
        val result = store.read(query)
        assertEquals(2, result.calendarCount)
        assertEquals(setOf(1L, 2L), result.entries.map { it.calendar.id }.toSet())
        assertEquals(0, provider.inserts)
        assertEquals(minOf(query.startMillis, query.allDayStartMillis) to maxOf(query.endMillis, query.allDayEndMillis), provider.instanceRange)
    }

    @Test fun timedAllDayCanceledDeletedAndMidnightBoundariesAreFilteredInTheProviderQuery() = runBlocking {
        fun instant(value: String) = Instant.parse(value).toEpochMilli()
        provider.addInstance(1, 1, event.startMillis, event.endMillis)
        provider.addInstance(2, 1, instant("2026-12-18T14:00:00Z"), instant("2026-12-18T16:00:00Z"))
        provider.addInstance(3, 1, query.startMillis - 1000, query.startMillis)
        provider.addInstance(4, 1, query.endMillis, query.endMillis + 1000)
        provider.addInstance(5, 1, instant("2026-12-18T00:00:00Z"), instant("2026-12-19T00:00:00Z"), allDay = true)
        provider.addInstance(6, 1, instant("2026-12-19T00:00:00Z"), instant("2026-12-20T00:00:00Z"), allDay = true)
        provider.addInstance(7, 1, event.startMillis, event.endMillis, status = Events.STATUS_CANCELED)
        provider.addInstance(8, 1, event.startMillis, event.endMillis, deleted = true)
        provider.addInstance(9, 1, event.startMillis, event.startMillis)
        assertEquals(setOf(1L, 2L, 6L, 9L), store.read(query).entries.map { it.eventId }.toSet())
        assertEquals(0, provider.inserts)
    }

    @Test fun readPermissionRevocationAndQueryFailureNeverReturnAnEmptySuccessfulAgenda() = runBlocking {
        provider.failInstances = true
        fails { store.read(query) }
        provider.failInstances = false
        shadowOf(app).denyPermissions(Manifest.permission.READ_CALENDAR)
        fails { store.read(query) }
        assertEquals(0, provider.inserts)
    }

    @Test fun aLargeAgendaReportsThatItWasTruncated() = runBlocking {
        repeat(101) { provider.addInstance(it.toLong(), 1, event.startMillis + it * 60_000L, event.endMillis + it * 60_000L) }
        val result = store.read(query)
        assertEquals(100, result.entries.size)
        assertTrue(result.truncated)
        assertEquals((0L..99L).toList(), result.entries.map { it.eventId })
    }

    private suspend fun fails(block: suspend () -> Any) {
        try { block(); fail("Unverified calendar operation must fail") } catch (_: IllegalStateException) { } catch (_: IllegalArgumentException) { }
    }

    private class CalendarTestProvider : ContentProvider() {
        lateinit var db: SQLiteDatabase
        var inserts = 0
        var hideEventReads = false
        var failEventList = false
        var alterInsert = false
        var failInstances = false
        var instanceRange: Pair<Long, Long>? = null
        override fun onCreate(): Boolean {
            db = SQLiteDatabase.create(null)
            db.execSQL("CREATE TABLE calendars (_id INTEGER PRIMARY KEY, ${Calendars.CALENDAR_DISPLAY_NAME} TEXT, ${Calendars.ACCOUNT_NAME} TEXT, ${Calendars.ACCOUNT_TYPE} TEXT, ${Calendars.CALENDAR_ACCESS_LEVEL} INTEGER, ${Calendars.SYNC_EVENTS} INTEGER)")
            db.execSQL("CREATE TABLE events (_id INTEGER PRIMARY KEY AUTOINCREMENT, ${Events.CALENDAR_ID} INTEGER, ${Events.TITLE} TEXT, ${Events.DTSTART} INTEGER, ${Events.DTEND} INTEGER, ${Events.EVENT_TIMEZONE} TEXT, ${Events.EVENT_LOCATION} TEXT, ${Events.DESCRIPTION} TEXT, ${Events.ALL_DAY} INTEGER, ${Events.DELETED} INTEGER DEFAULT 0, ${Events.STATUS} INTEGER)")
            db.execSQL("CREATE TABLE instances (${Instances.EVENT_ID} INTEGER, ${Instances.CALENDAR_ID} INTEGER, ${Instances.TITLE} TEXT, ${Instances.BEGIN} INTEGER, ${Instances.END} INTEGER, ${Instances.ALL_DAY} INTEGER, ${Instances.EVENT_LOCATION} TEXT, ${Instances.DESCRIPTION} TEXT, ${Events.DELETED} INTEGER DEFAULT 0, ${Instances.STATUS} INTEGER)")
            return true
        }
        fun addCalendar(id: Long, type: String, access: Int, synced: Int) {
            db.execSQL("INSERT INTO calendars VALUES (?, ?, ?, ?, ?, ?)", arrayOf<Any>(id, "予定$id", "user$id@example.invalid", type, access, synced))
        }
        fun addInstance(id: Long, calendarId: Long, begin: Long, end: Long, allDay: Boolean = false, status: Int = Events.STATUS_CONFIRMED, deleted: Boolean = false) {
            db.insertOrThrow("instances", null, ContentValues().apply {
                put(Instances.EVENT_ID, id); put(Instances.CALENDAR_ID, calendarId); put(Instances.TITLE, "予定$id")
                put(Instances.BEGIN, begin); put(Instances.END, end); put(Instances.ALL_DAY, if (allDay) 1 else 0)
                put(Instances.EVENT_LOCATION, "場所"); put(Instances.DESCRIPTION, "メモ")
                put(Instances.STATUS, status); put(Events.DELETED, if (deleted) 1 else 0)
            })
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
            val table = uri.pathSegments.first()
            if (table == "instances") {
                if (failInstances) return null
                val dates = uri.pathSegments.takeLast(2).map(String::toLong)
                instanceRange = dates[0] to dates[1]
                return db.query(table, projection, selection, selectionArgs, null, null, sortOrder)
            }
            if (table == "events" && uri.pathSegments.size == 2 && hideEventReads) return null
            if (table == "events" && uri.pathSegments.size == 1 && failEventList) return null
            val byId = uri.pathSegments.getOrNull(1)
            return db.query(table, projection, if (byId != null) "_id=?" else selection, if (byId != null) arrayOf(byId) else selectionArgs, null, null, sortOrder)
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            inserts++
            val actual = ContentValues(requireNotNull(values))
            if (alterInsert) actual.put(Events.TITLE, "変更されたタイトル")
            val id = db.insertOrThrow("events", null, actual)
            return uri.buildUpon().appendPath(id.toString()).build()
        }
        override fun getType(uri: Uri): String? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = error("Must not update existing events")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Must not delete events")
    }
}
