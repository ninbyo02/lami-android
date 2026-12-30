package io.github.ninbyo02.lami.skills.calendar

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class GoogleCalendar(val id: Long, val name: String, val account: String)
internal data class CalendarSaveReceipt(
    val uri: Uri,
    val calendar: GoogleCalendar,
    val event: CalendarEvent,
    val alreadyExists: Boolean,
    val syncRequested: Boolean = false,
)

internal interface GoogleCalendarStore {
    suspend fun calendars(): List<GoogleCalendar>
    suspend fun save(calendarId: Long, event: CalendarEvent): CalendarSaveReceipt
}

internal fun hasCalendarPermissions(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
        context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

internal fun hasCalendarReadPermission(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

/** Writes through the device's Google sync adapter; this does not assert cloud sync completion. */
internal class AndroidGoogleCalendarStore(
    context: Context,
    private val requestSync: (Account?, String, Bundle) -> Unit = ContentResolver::requestSync,
) : GoogleCalendarStore, GoogleCalendarReader {
    private val app = context.applicationContext
    private val resolver: ContentResolver get() = app.contentResolver

    override suspend fun calendars(): List<GoogleCalendar> = withContext(Dispatchers.IO) {
        checkPermissions()
        readCalendars()
    }

    suspend fun readableCalendars(): List<GoogleCalendar> = withContext(Dispatchers.IO) {
        checkReadPermission()
        readCalendars(Calendars.CAL_ACCESS_READ)
    }

    private fun readCalendars(minimumAccess: Int = Calendars.CAL_ACCESS_CONTRIBUTOR): List<GoogleCalendar> {
        val projection = arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_NAME)
        val selection = "${Calendars.ACCOUNT_TYPE}=? AND ${Calendars.CALENDAR_ACCESS_LEVEL}>=? AND ${Calendars.SYNC_EVENTS}=1"
        return requireNotNull(resolver.query(Calendars.CONTENT_URI, projection, selection,
            arrayOf("com.google", minimumAccess.toString()), null)) {
            "Googleカレンダーの一覧を読み取れませんでした。"
        }.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(GoogleCalendar(cursor.getLong(0), cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty()))
                }
            }.sortedWith(compareBy({ it.account }, { it.name }, { it.id }))
        }
    }

    override suspend fun read(query: CalendarQuery): CalendarAgenda = readAgenda(query)

    suspend fun readCalendar(query: CalendarQuery, calendarId: Long, account: String): CalendarAgenda =
        readAgenda(query) { it.id == calendarId && it.account == account }

    private suspend fun readAgenda(
        query: CalendarQuery,
        include: (GoogleCalendar) -> Boolean = { true },
    ): CalendarAgenda = withContext(Dispatchers.IO) {
        checkReadPermission()
        val readable = readCalendars(Calendars.CAL_ACCESS_READ).filter(include)
        if (readable.isEmpty()) return@withContext CalendarAgenda(query, 0, emptyList())
        val byId = readable.associateBy { it.id }
        val uri = Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, minOf(query.startMillis, query.allDayStartMillis))
            ContentUris.appendId(it, maxOf(query.endMillis, query.allDayEndMillis))
        }.build()
        val projection = arrayOf(Instances.EVENT_ID, Instances.CALENDAR_ID, Instances.TITLE, Instances.BEGIN,
            Instances.END, Instances.ALL_DAY, Instances.EVENT_LOCATION, Instances.DESCRIPTION)
        val entries = mutableListOf<CalendarAgendaEntry>()
        var truncated = false
        for (chunk in readable.chunked(100)) {
            // Timed events use the device zone; all-day dates retain their UTC date labels.
            val interval = "${Instances.BEGIN}<? AND (${Instances.END}>? OR (${Instances.BEGIN}=${Instances.END} AND ${Instances.BEGIN}>=?))"
            val selection = "${Instances.CALENDAR_ID} IN (${chunk.joinToString(",") { "?" }})" +
                " AND ${Events.DELETED}=0 AND (${Instances.STATUS} IS NULL OR ${Instances.STATUS}!=${Instances.STATUS_CANCELED})" +
                " AND ((COALESCE(${Instances.ALL_DAY},0)=0 AND $interval) OR (${Instances.ALL_DAY}=1 AND $interval))"
            val args = chunk.map { it.id.toString() } + listOf(query.endMillis, query.startMillis, query.startMillis,
                query.allDayEndMillis, query.allDayStartMillis, query.allDayStartMillis).map(Long::toString)
            requireNotNull(resolver.query(uri, projection, selection, args.toTypedArray(), "${Instances.BEGIN} ASC, ${Instances.EVENT_ID} ASC")) {
                "カレンダーの予定を読み取れませんでした。"
            }.use { cursor ->
                var count = 0
                while (cursor.moveToNext()) {
                    if (++count > 100) { truncated = true; break }
                    val calendar = byId[cursor.getLong(1)] ?: continue
                    val entry = CalendarAgendaEntry(cursor.getLong(0), calendar, cursor.getString(2).orEmpty().take(200), cursor.getLong(3),
                        cursor.getLong(4), cursor.getInt(5) != 0, cursor.getString(6).orEmpty().take(1000), cursor.getString(7).orEmpty().take(2000))
                    if (entry.overlaps(query)) entries += entry
                }
            }
        }
        val sorted = entries.distinctBy { listOf(it.calendar.id, it.eventId, it.beginMillis, it.endMillis) }
            .sortedWith(compareBy<CalendarAgendaEntry> { it.beginMillis }.thenBy { it.calendar.id }.thenBy { it.eventId })
        CalendarAgenda(query, readable.size, sorted.take(100), truncated || sorted.size > 100)
    }

    override suspend fun save(calendarId: Long, event: CalendarEvent): CalendarSaveReceipt = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            checkPermissions()
            require(event.title.isNotBlank() && event.endMillis > event.startMillis) { "予定の日時・タイトルを確認してください。" }
            val calendar = readCalendars().singleOrNull { it.id == calendarId }
                ?: throw IllegalArgumentException("保存先が利用できません。Googleカレンダーを選び直してください。")
            // Check before every attempt, including retries after an uncertain provider response.
            val duplicateSelection = "${Events.CALENDAR_ID}=? AND ${Events.TITLE}=? AND ${Events.DTSTART}=? AND ${Events.DTEND}=?" +
                " AND ${Events.EVENT_TIMEZONE}=? AND COALESCE(${Events.EVENT_LOCATION}, '')=?" +
                " AND COALESCE(${Events.DESCRIPTION}, '')=? AND ${Events.DELETED}=0" +
                " AND (${Events.STATUS} IS NULL OR ${Events.STATUS}!=${Events.STATUS_CANCELED})"
            val duplicateArgs = arrayOf(
                calendarId.toString(),
                event.title,
                event.startMillis.toString(),
                event.endMillis.toString(),
                event.timeZone,
                event.location,
                event.description,
            )
            val duplicate = requireNotNull(
                resolver.query(Events.CONTENT_URI, arrayOf(Events._ID), duplicateSelection, duplicateArgs, null)
            ) {
                "重複する予定を確認できませんでした。登録は開始していません。"
            }.use { if (it.moveToFirst()) ContentUris.withAppendedId(Events.CONTENT_URI, it.getLong(0)) else null }
            if (duplicate != null) {
                val existing = readEvent(duplicate, calendarId)
                check(existing == event) {
                    "既存の予定を確認できませんでした。カレンダーを確認してから再試行してください。"
                }
                return@withLock receipt(duplicate, calendar, existing, alreadyExists = true)
            }
            val values = ContentValues().apply {
                put(Events.CALENDAR_ID, calendarId)
                put(Events.TITLE, event.title)
                put(Events.DTSTART, event.startMillis)
                put(Events.DTEND, event.endMillis)
                put(Events.EVENT_TIMEZONE, event.timeZone)
                put(Events.EVENT_LOCATION, event.location)
                put(Events.DESCRIPTION, event.description)
                put(Events.ALL_DAY, 0)
            }
            // If an insert throws after committing, a retry finds the same event above.
            val uri = resolver.insert(Events.CONTENT_URI, values)
                ?: throw IllegalStateException("保存結果を確認できませんでした。カレンダーを確認してから再試行してください。")
            val actual = readEvent(uri, calendarId)
            check(actual == event) { "保存した内容を確認できませんでした。カレンダーを確認してから再試行してください。" }
            receipt(uri, calendar, actual, alreadyExists = false)
        }
    }

    private fun receipt(uri: Uri, calendar: GoogleCalendar, event: CalendarEvent, alreadyExists: Boolean): CalendarSaveReceipt {
        // Publish only after read-back verification. A failed refresh must never turn a
        // committed write into a failed save or encourage a second insertion.
        val requested = refreshGoogleCalendar(app, uri, calendar, requestSync)
        return CalendarSaveReceipt(uri, calendar, event, alreadyExists, requested)
    }

    private fun readEvent(uri: Uri, calendarId: Long): CalendarEvent {
        val projection = arrayOf(Events.CALENDAR_ID, Events.TITLE, Events.DTSTART, Events.DTEND,
            Events.EVENT_TIMEZONE, Events.EVENT_LOCATION, Events.DESCRIPTION, Events.DELETED)
        val error = "保存結果を確認できませんでした。カレンダーを確認してから再試行してください。"
        return requireNotNull(resolver.query(uri, projection, null, null, null)) { error }.use {
            check(it.moveToFirst() && it.getLong(0) == calendarId && it.getInt(7) == 0) { error }
            CalendarEvent(it.getString(1).orEmpty(), it.getLong(2), it.getLong(3), it.getString(4).orEmpty(),
                it.getString(5).orEmpty(), it.getString(6).orEmpty())
        }
    }

    private fun checkPermissions() {
        check(hasCalendarPermissions(app)) { "カレンダーの読み取りと書き込みを許可してください。" }
    }

    private fun checkReadPermission() {
        check(hasCalendarReadPermission(app)) { "カレンダーの読み取りを許可してください。" }
    }

    companion object {
        private val writeMutex = Mutex()
    }
}

/** Request immediate calendar sync without changing settings or requiring account-sharing permission. */
@Suppress("DEPRECATION")
internal fun refreshGoogleCalendar(
    context: Context,
    eventUri: Uri,
    calendar: GoogleCalendar,
    requestSync: (Account?, String, Bundle) -> Unit = ContentResolver::requestSync,
): Boolean {
    val resolver = context.contentResolver
    // Some calendar views observe the table URI rather than descendants of the
    // provider's root URI. Refresh both event details and the instances/day view.
    for (uri in listOf(CalendarContract.CONTENT_URI, Events.CONTENT_URI, Instances.CONTENT_URI, eventUri).distinct()) {
        try { resolver.notifyChange(uri, null, false) } catch (_: RuntimeException) { /* The event is already saved. */ }
    }
    if (calendar.account.isBlank()) return false
    // Calendar permission exposes the save destination, but need not make its
    // account visible to AccountManager. Android silently drops an account-scoped
    // request in that case. A null account is the public calendar-wide sync API.
    val visible = try {
        AccountManager.get(context).getAccountsByType("com.google").any { it.name == calendar.account }
    } catch (_: SecurityException) { false }
    val account = if (visible) Account(calendar.account, "com.google") else null
    return try {
        requestSync(account, CalendarContract.AUTHORITY, Bundle().apply {
            putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
        })
        true
    } catch (_: RuntimeException) { false }
}
