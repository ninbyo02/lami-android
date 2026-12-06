package io.github.ninbyo02.lami.skills.calendar

import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import android.util.Log

internal enum class CalendarEventView { EVENT, DAY }
internal class CalendarEventOpenException : IllegalStateException("The calendar app did not open")

/** Viewing a verified receipt never inserts another event or uses the editor intent. */
internal suspend fun openSavedCalendarEvent(
    context: Context,
    receipt: CalendarSaveReceipt,
    awaitDeparture: suspend () -> Boolean = { true },
    startActivity: (Intent) -> Unit = context::startActivity,
): CalendarEventView {
    val event = Intent(Intent.ACTION_VIEW)
        // Supplying the type avoids a separate provider lookup during launch.
        .setDataAndType(receipt.uri, "vnd.android.cursor.item/event")
        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, receipt.event.startMillis)
        .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, receipt.event.endMillis)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
    val day = Intent(Intent.ACTION_VIEW)
        .setDataAndType(ContentUris.withAppendedId(CalendarContract.CONTENT_URI.buildUpon().appendPath("time").build(),
            receipt.event.startMillis), "time/epoch")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
    var lastError: RuntimeException? = null
    for ((intent, result) in listOf(event to CalendarEventView.EVENT, day to CalendarEventView.DAY)) {
        // Prefer Google Calendar, then allow another installed calendar handler.
        // If event details are refused, the saved date remains a useful fallback.
        for (target in listOf(Intent(intent).setPackage("com.google.android.calendar"), intent)) {
            try {
                startActivity(target)
                // Some devices accept a cold launch without leaving the caller.
                // Only consider it open once the caller observes the transition.
                if (awaitDeparture()) return result
                lastError = CalendarEventOpenException()
            } catch (error: ActivityNotFoundException) { lastError = error }
            catch (error: SecurityException) {
                Log.w("LamiCalendar", "Calendar view was refused; trying another handler", error)
                lastError = error
            }
        }
    }
    throw checkNotNull(lastError)
}
