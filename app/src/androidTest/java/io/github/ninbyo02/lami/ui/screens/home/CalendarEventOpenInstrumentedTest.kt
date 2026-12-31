package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.accounts.AccountManager
import android.content.ContentUris
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.lifecycle.LifecycleEventObserver
import io.github.ninbyo02.lami.skills.calendar.CalendarAppointmentDraft
import io.github.ninbyo02.lami.skills.calendar.CalendarEvent
import io.github.ninbyo02.lami.skills.calendar.CalendarPreparedInput
import io.github.ninbyo02.lami.skills.calendar.CalendarSaveReceipt
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendar
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendarStore
import io.github.ninbyo02.lami.skills.calendar.refreshGoogleCalendar
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Opted-in receipt/button test against an existing event. Never inserts or edits calendar data. */
class CalendarEventOpenInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.READ_CALENDAR)

    @Test fun theFirstReceiptButtonOpensTheExistingEventWithoutCalendarWrites() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("calendarOpenReadOnly") == "true")
        val id = requireNotNull(args.getString("calendarOpenEventId")).toLong()
        val uri = ContentUris.withAppendedId(Events.CONTENT_URI, id)
        val context = instrumentation.targetContext
        val resolver = context.contentResolver
        var calendarId = 0L
        val event = requireNotNull(resolver.query(uri,
            arrayOf(Events.CALENDAR_ID, Events.TITLE, Events.DTSTART, Events.DTEND, Events.EVENT_TIMEZONE, Events.EVENT_LOCATION, Events.DESCRIPTION),
            "${Events.DELETED}=0", null, null)).use {
            check(it.moveToFirst())
            calendarId = it.getLong(0)
            CalendarEvent(it.getString(1).orEmpty(), it.getLong(2), it.getLong(3), it.getString(4).orEmpty(),
                it.getString(5).orEmpty(), it.getString(6).orEmpty())
        }
        val calendar = requireNotNull(resolver.query(ContentUris.withAppendedId(Calendars.CONTENT_URI, calendarId),
            arrayOf(Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_NAME, Calendars.ACCOUNT_TYPE), null, null, null)).use {
            check(it.moveToFirst() && it.getString(2) == "com.google")
            GoogleCalendar(calendarId, it.getString(0).orEmpty(), it.getString(1).orEmpty())
        }
        val accountVisible = AccountManager.get(context).getAccountsByType("com.google").any { it.name == calendar.account }
        val syncRequested = refreshGoogleCalendar(context, uri, calendar)
        assertEquals("Immediate sync requires a visible calendar account", accountVisible, syncRequested)
        instrumentation.sendStatus(0, Bundle().apply {
            putBoolean("calendar_account_visible", accountVisible)
        })
        val receipt = CalendarSaveReceipt(uri, calendar, event, true, syncRequested)
        val zone = ZoneId.of(event.timeZone)
        val start = Instant.ofEpochMilli(event.startMillis).atZone(zone)
        val end = Instant.ofEpochMilli(event.endMillis).atZone(zone)
        val time = DateTimeFormatter.ofPattern("HH:mm")
        val input = CalendarPreparedInput(CalendarAppointmentDraft(event.title, start.toLocalDate().toString(), time.format(start),
            end.toLocalDate().toString(), time.format(end), zone.id, event.location, event.description), "")
        val store = object : GoogleCalendarStore {
            override suspend fun calendars() = listOf(calendar)
            override suspend fun save(calendarId: Long, event: CalendarEvent): CalendarSaveReceipt {
                assertEquals(calendar.id, calendarId)
                assertEquals(receipt.event, event)
                return receipt // Deliberately return the existing event; no provider write.
            }
        }
        lateinit var conversation: CalendarSchedulingConversation
        var launches = 0
        val observedAt = SystemClock.uptimeMillis()
        compose.runOnUiThread {
            compose.activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("calendar_lifecycle", "${SystemClock.uptimeMillis() - observedAt}ms $event ${compose.activity.lifecycle.currentState}")
                })
            })
        }
        val launchContext = object : ContextWrapper(compose.activity) {
            override fun startActivity(intent: Intent) {
                launches++
                val target = Intent(intent)
                val result = try { super.startActivity(target); "accepted" }
                catch (error: RuntimeException) {
                    instrumentation.sendStatus(0, Bundle().apply { putString("calendar_launch_error", error.stackTraceToString()) })
                    throw error
                }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("calendar_launch_intent", target.toString())
                    putString("calendar_launch_result", result)
                    putString("calendar_launch_lifecycle", "${SystemClock.uptimeMillis() - observedAt}ms ${compose.activity.lifecycle.currentState}")
                })
            }
        }
        compose.setContent {
            val scope = rememberCoroutineScope()
            conversation = remember { CalendarSchedulingConversation(scope, { _, _ -> input }, store,
                CalendarMessagePorts({ _, _, _ -> }, { _, _ -> })) }
            CompositionLocalProvider(LocalContext provides launchContext) {
                MaterialTheme { CalendarScheduleDialog(conversation) }
            }
        }
        compose.runOnIdle { conversation.open(7, "カレンダーに登録して", emptyList()) }
        compose.waitUntil(5000) { conversation.pending != null }
        compose.runOnIdle { conversation.loadCalendars() }
        compose.waitUntil(5000) { conversation.calendars.isNotEmpty() }
        compose.onNodeWithTag("calendar-save").performClick()
        compose.waitUntil(5000) { conversation.receipt != null }
        compose.waitForIdle()
        compose.onNodeWithText("カレンダーへの保存を確認しました").assertIsDisplayed()
        instrumentation.sendStatus(0, Bundle().apply {
            putString("calendar_before_open_package", instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString())
            putBoolean("calendar_sync_requested", syncRequested)
        })
        capture("calendar-before-first-open.png")
        // Use a system-injected user tap for an external activity transition.
        // Compose's local click dispatch does not supply a system user gesture.
        val button = compose.onNodeWithTag("calendar-open-event").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val window = Rect()
        requireNotNull(instrumentation.uiAutomation.rootInActiveWindow).apply { refresh(); getBoundsInScreen(window) }
        val x = window.left + button.center.x
        val y = window.top + button.center.y
        instrumentation.sendStatus(0, Bundle().apply {
            putString("calendar_click_coordinates", "$x,$y; window=$window; button=$button")
        })
        val downTime = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        val deadline = SystemClock.uptimeMillis() + 5000
        var displayed = false
        while (!displayed && SystemClock.uptimeMillis() < deadline) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            displayed = root?.packageName?.toString() == "com.google.android.calendar" &&
                root.findAccessibilityNodeInfosByText(event.title).isNotEmpty()
            if (!displayed) {
                // rememberCoroutineScope uses the Compose test scheduler, including
                // the UI's launch timeout. Advance it while waiting on another app.
                compose.mainClock.advanceTimeBy(100)
                SystemClock.sleep(100)
            }
        }
        if (displayed) instrumentation.uiAutomation.waitForIdle(300, 3000)
        capture("calendar-open-first-receipt.png")
        instrumentation.sendStatus(0, Bundle().apply {
            putBoolean("calendar_sync_requested", syncRequested)
            putBoolean("calendar_first_click_opened_event", displayed)
            putInt("calendar_provider_writes", 0)
            putInt("calendar_launch_attempts", launches)
            val root = instrumentation.uiAutomation.rootInActiveWindow
            putString("calendar_after_open_package", root?.packageName?.toString())
            putString("calendar_after_open_tree", root?.toString())
        })
        assertTrue("The first click must show the existing event in Google Calendar", displayed)
    }

    private fun capture(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
            File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            bitmap.recycle()
        }
    }
}
