package io.github.ninbyo02.lami.ui.screens.home

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import io.github.ninbyo02.lami.skills.calendar.AndroidGoogleCalendarStore
import java.util.UUID

/** Call only in an opted-in emulator test. Deleting this calendar also deletes its own events. */
internal class CalendarProviderTestSandbox private constructor(private val context: Context, private val uri: Uri, val id: Long) {
    val store = AndroidGoogleCalendarStore(context)
    fun close() { context.contentResolver.delete(uri, null, null) }

    companion object {
        suspend fun create(context: Context): CalendarProviderTestSandbox {
            AndroidGoogleCalendarStore(context).calendars()
            val account = "lami-calendar-read-${UUID.randomUUID()}@example.invalid"
            val base = Calendars.CONTENT_URI.buildUpon()
                .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                .appendQueryParameter(Calendars.ACCOUNT_NAME, account)
                .appendQueryParameter(Calendars.ACCOUNT_TYPE, "com.google").build()
            val inserted = requireNotNull(context.contentResolver.insert(base, ContentValues().apply {
                put(Calendars.ACCOUNT_NAME, account); put(Calendars.ACCOUNT_TYPE, "com.google")
                put(Calendars.NAME, "LAMI read test"); put(Calendars.CALENDAR_DISPLAY_NAME, "LAMI read test")
                put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
                put(Calendars.OWNER_ACCOUNT, account); put(Calendars.CALENDAR_TIME_ZONE, "Asia/Tokyo")
                put(Calendars.SYNC_EVENTS, 1); put(Calendars.VISIBLE, 1)
            }))
            val id = requireNotNull(inserted.lastPathSegment).toLong()
            return CalendarProviderTestSandbox(context, base.buildUpon().appendPath(id.toString()).build(), id)
        }
    }
}
