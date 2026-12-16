package io.github.ninbyo02.lami.spaces

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import io.github.ninbyo02.lami.skills.calendar.AndroidGoogleCalendarStore
import io.github.ninbyo02.lami.skills.calendar.CalendarAgenda
import io.github.ninbyo02.lami.skills.calendar.CalendarQuery
import io.github.ninbyo02.lami.skills.calendar.hasCalendarReadPermission
import java.time.Clock
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

internal const val SPACE_CALENDAR_SLOT = "data-lami-calendar"

internal data class SpaceCalendarLink(val calendarId: Long, val account: String)

internal sealed interface SpaceCalendarSnapshot {
    data object Loading : SpaceCalendarSnapshot
    data object PermissionRequired : SpaceCalendarSnapshot
    data object Unavailable : SpaceCalendarSnapshot
    data object Failed : SpaceCalendarSnapshot
    data class Ready(val agenda: CalendarAgenda) : SpaceCalendarSnapshot
}

internal fun observeSpaceCalendar(context: Context, link: SpaceCalendarLink): Flow<SpaceCalendarSnapshot> {
    val app = context.applicationContext
    val calendar = AndroidGoogleCalendarStore(app)
    return flow<SpaceCalendarSnapshot> {
        if (!hasCalendarReadPermission(app)) {
            emit(SpaceCalendarSnapshot.PermissionRequired)
            return@flow
        }

        emitAll(calendarChanges(app).map {
            try {
                val clock = Clock.systemDefaultZone()
                val today = LocalDate.now(clock)
                val query = CalendarQuery(today, today.plusDays(7), clock.zone)
                val agenda = calendar.readCalendar(query, link.calendarId, link.account)
                if (agenda.calendarCount == 0) SpaceCalendarSnapshot.Unavailable else SpaceCalendarSnapshot.Ready(agenda)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                calendarFailure(app)
            }
        })
    }.catch { failure ->
        if (failure !is RuntimeException || failure is CancellationException) throw failure
        emit(calendarFailure(app))
    }.distinctUntilChanged()
}

private fun calendarFailure(context: Context): SpaceCalendarSnapshot =
    if (hasCalendarReadPermission(context)) SpaceCalendarSnapshot.Failed else SpaceCalendarSnapshot.PermissionRequired

private fun calendarChanges(context: Context): Flow<Unit> = callbackFlow {
    val resolver = context.contentResolver
    val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { trySend(Unit) }
    }
    val dateChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { trySend(Unit) }
    }
    val filter = IntentFilter().apply {
        addAction(Intent.ACTION_DATE_CHANGED)
        addAction(Intent.ACTION_TIME_CHANGED)
        addAction(Intent.ACTION_TIMEZONE_CHANGED)
    }
    resolver.registerContentObserver(CalendarContract.CONTENT_URI, true, observer)
    try {
        ContextCompat.registerReceiver(context, dateChanges, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            trySend(Unit)
            awaitClose()
        } finally {
            context.unregisterReceiver(dateChanges)
        }
    } finally {
        resolver.unregisterContentObserver(observer)
    }
}.conflate()
