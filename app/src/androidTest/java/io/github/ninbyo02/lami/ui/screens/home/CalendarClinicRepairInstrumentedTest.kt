package io.github.ninbyo02.lami.ui.screens.home

import android.content.ContentValues
import android.content.Context
import android.os.Bundle
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.skills.calendar.AndroidGoogleCalendarStore
import io.github.ninbyo02.lami.skills.calendar.hasCalendarPermissions
import io.github.ninbyo02.lami.skills.calendar.hasKnownCalendarFacilityTypo
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit, fingerprint-pinned repair of the one reported appointment. No inserts or deletes. */
class CalendarClinicRepairInstrumentedTest {
    private val start = Instant.parse("2026-12-19T00:30:00Z").toEpochMilli()
    private val end = Instant.parse("2026-12-19T01:30:00Z").toEpochMilli()
    private val correctName = "お茶の水・井上眼科クリニック"
    private val columns = arrayOf(Events._ID, Events.CALENDAR_ID, Events.TITLE, Events.EVENT_LOCATION,
        Events.DTSTART, Events.DTEND, Events.EVENT_TIMEZONE, Events.DESCRIPTION, Events.ALL_DAY,
        Events.RRULE, Events.RDATE, Events.ORIGINAL_ID, Events.STATUS, Events.AVAILABILITY, Events.ACCESS_LEVEL, Events.HAS_ALARM)

    private fun rows(context: Context, where: String, args: Array<String>): List<Map<String, String?>> =
        requireNotNull(context.contentResolver.query(Events.CONTENT_URI, columns, where, args, Events._ID)).use { cursor ->
            buildList { while (cursor.moveToNext()) add(columns.withIndex().associate { (index, name) ->
                name to if (cursor.isNull(index)) null else cursor.getString(index)
            }) }
        }

    private fun reminders(context: Context, id: String): List<String> = requireNotNull(context.contentResolver.query(
        Reminders.CONTENT_URI, arrayOf(Reminders._ID, Reminders.MINUTES, Reminders.METHOD), "${Reminders.EVENT_ID}=?", arrayOf(id), Reminders._ID,
    )).use { cursor -> buildList { while (cursor.moveToNext()) add((0..2).joinToString(":") { cursor.getString(it).orEmpty() }) } }

    private fun fingerprint(row: Map<String, String?>, reminders: List<String>): String {
        val source = columns.joinToString("\u0000") { "${row[it]?.length ?: -1}:${row[it].orEmpty()}" } + "\u0000" + reminders.joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256").digest(source.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    @Test fun inspectOrRepairTheReportedClinicAppointment() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("repairCalendarClinic") == "true")
        val context = instrumentation.targetContext
        require(hasCalendarPermissions(context))
        val google = AndroidGoogleCalendarStore(context).calendars().map { it.id.toString() }.toSet()
        val candidates = rows(context, "${Events.DTSTART}=? AND ${Events.DTEND}=? AND ${Events.DELETED}=0", arrayOf(start.toString(), end.toString()))
            .filter { row ->
                val name = row[Events.TITLE].orEmpty() + " " + row[Events.EVENT_LOCATION].orEmpty()
                row[Events.CALENDAR_ID] in google && row[Events.ALL_DAY] == "0" && row[Events.STATUS] != Events.STATUS_CANCELED.toString() &&
                    row[Events.RRULE].isNullOrEmpty() && row[Events.RDATE].isNullOrEmpty() && row[Events.ORIGINAL_ID].isNullOrEmpty() &&
                    "お茶の水" in name && "井上" in name && "クリニック" in name
            }
        val summaries = JSONArray(candidates.map { row ->
            val id = requireNotNull(row[Events._ID])
            JSONObject().put("id", id).put("title", row[Events.TITLE]).put("location", row[Events.EVENT_LOCATION])
                .put("start_millis", start).put("end_millis", end)
                .put("needs_correction", hasKnownCalendarFacilityTypo(row[Events.TITLE].orEmpty()) || hasKnownCalendarFacilityTypo(row[Events.EVENT_LOCATION].orEmpty()))
                .put("fingerprint", fingerprint(row, reminders(context, id)))
        })
        instrumentation.sendStatus(0, Bundle().apply { putString("calendar_clinic_candidates", summaries.toString()) })
        if (args.getString("repairCalendarClinicCommit") != "true") return@runBlocking
        require(candidates.size == 1) { "The appointment must be unique; no changes made" }
        val before = candidates.single()
        val id = requireNotNull(before[Events._ID])
        require(args.getString("repairCalendarClinicEventId") == id)
        val alarms = reminders(context, id)
        require(args.getString("repairCalendarClinicFingerprint") == fingerprint(before, alarms)) { "Appointment changed; inspect again" }
        require(hasKnownCalendarFacilityTypo(before[Events.TITLE].orEmpty()) || hasKnownCalendarFacilityTypo(before[Events.EVENT_LOCATION].orEmpty()))
        val name = Regex("お茶の水[・·∙ \\t　]*井上眼科料?クリニック")
        val title = name.replace(before[Events.TITLE].orEmpty(), correctName)
        val location = name.replace(before[Events.EVENT_LOCATION].orEmpty(), correctName)
        require(!hasKnownCalendarFacilityTypo(title) && !hasKnownCalendarFacilityTypo(location))
        require(title != before[Events.TITLE] || location != before[Events.EVENT_LOCATION])
        val changed = context.contentResolver.update(Events.CONTENT_URI, ContentValues().apply {
            put(Events.TITLE, title); put(Events.EVENT_LOCATION, location)
        }, "${Events._ID}=? AND ${Events.DTSTART}=? AND ${Events.DTEND}=? AND ${Events.TITLE}=? AND COALESCE(${Events.EVENT_LOCATION},'')=? AND ${Events.CALENDAR_ID}=? AND ${Events.DELETED}=0",
            arrayOf(id, start.toString(), end.toString(), before[Events.TITLE].orEmpty(), before[Events.EVENT_LOCATION].orEmpty(), requireNotNull(before[Events.CALENDAR_ID])))
        assertEquals(1, changed)
        val after = rows(context, "${Events._ID}=?", arrayOf(id)).single()
        assertEquals(title, after[Events.TITLE]); assertEquals(location, after[Events.EVENT_LOCATION])
        val preserved = columns.filterNot { it == Events.TITLE || it == Events.EVENT_LOCATION }
        assertEquals(before.filterKeys { it in preserved }, after.filterKeys { it in preserved })
        assertEquals(alarms, reminders(context, id))
        val report = JSONObject().put("id", id).put("title", title).put("location", location)
            .put("updated_rows", changed).put("time_and_memo_preserved", true).put("reminders_preserved", true)
        File(context.filesDir, "calendar-clinic-repair-receipt.json").writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("calendar_clinic_repaired", report.toString()) })
    }
}
