package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import java.io.File
import org.robolectric.Shadows.shadowOf
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ChatTimersTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun realRegistrationAndDurableStatePrecedeTheSuccessReceipt() {
        val f = Fixture(folder.root)
        val outcome = f.timers.start(2_400_000)
        assertTrue(outcome.success)
        val record = f.reopen().records().single()
        assertEquals(outcome.timerId, record.id)
        assertEquals(2_400_000, f.timers.remaining(record))
        assertEquals(f.epoch + 2_400_000, f.alarms.pending[record.id]!!.deadlineEpochMs)
        f.epoch += 3_600_000
        assertEquals(2_400_000, f.timers.remaining(record))
        f.elapsed += 1234
        assertEquals(2_398_766, f.timers.remaining(record))
    }

    @Test fun unavailablePermissionsFailedRegistrationAndCancelledRequestsNeverClaimAStart() {
        val f = Fixture(folder.root)
        f.alerts.enabled = false
        assertEquals(TIMER_NOTIFICATION_PERMISSION, f.timers.start(40_000).status)
        f.alerts.enabled = true; f.alarms.enabled = false
        assertEquals(TIMER_ALARM_PERMISSION, f.timers.start(40_000).status)
        f.alarms.enabled = true; f.alarms.fail = true
        assertFalse(f.timers.start(40_000).success)
        assertTrue(f.alarms.pending.isEmpty()); assertTrue(f.reopen().records().isEmpty())
        f.alarms.fail = false
        assertFalse(f.timers.start(40_000) { false }.success)
        assertTrue(f.alarms.pending.isEmpty()); assertTrue(f.reopen().records().isEmpty())
    }

    @Test fun aDueTimerNotifiesOnceAndNotificationStopIsPersistent() {
        val f = Fixture(folder.root); val id = f.timers.start(3000).timerId!!
        f.elapsed += 3000; f.epoch += 3000
        f.timers.dispatch(id); f.reopen().dispatch(id)
        assertEquals(1, f.alerts.calls)
        assertTrue(f.alerts.audible.single())
        assertEquals(ChatTimerStatus.FINISHED, f.reopen().records().single().status)
        f.timers.stop(id)
        assertTrue(f.alerts.active.isEmpty())
        assertEquals(ChatTimerStatus.DISMISSED, f.reopen().records().single().status)
    }

    @Test fun cancellationSurvivesProcessRecreationAndPreventsLateAlarmDelivery() {
        val f = Fixture(folder.root); val id = f.timers.start(3000).timerId!!
        assertTrue(f.timers.stop(id)); assertTrue(f.alarms.pending.isEmpty())
        f.elapsed += 5000; f.epoch += 5000; f.reopen().dispatch(id)
        assertEquals(0, f.alerts.calls)
        assertEquals(ChatTimerStatus.CANCELLED, f.reopen().records().single().status)
    }

    @Test fun earlyOrWallClockAdjustedDeliveryCannotFinishBeforeElapsedTime() {
        val f = Fixture(folder.root); val id = f.timers.start(60_000).timerId!!
        f.epoch += 3_600_000
        f.timers.dispatch(id)
        assertEquals(0, f.alerts.calls)
        assertEquals(f.epoch + 60_000, f.alarms.pending[id]!!.deadlineEpochMs)
        f.epoch -= 7_200_000; f.timers.restore()
        assertEquals(f.epoch + 60_000, f.alarms.pending[id]!!.deadlineEpochMs)
        assertEquals(60_000, f.reopen().remaining(f.reopen().records().single()))
    }

    @Test fun rebootRecoveryKeepsTheOriginalDeadlineAndLateRecoveryIsSilent() {
        val f = Fixture(folder.root); val id = f.timers.start(2_400_000).timerId!!
        f.boot++; f.elapsed = 1000; f.epoch += 600_000
        f.reopen().restore()
        val next = f.reopen().records().single()
        assertEquals(id, next.id); assertEquals(1_800_000, f.timers.remaining(next))
        f.boot++; f.elapsed = 1000; f.epoch += 2_100_000
        f.reopen().restore()
        assertEquals(1, f.alerts.calls); assertFalse(f.alerts.audible.single())
        f.reopen().restore(); assertEquals(1, f.alerts.calls)
    }

    @Test fun stopPrefersSoundingNotificationsAndDoesNotEraseAnotherRunningTimer() {
        val f = Fixture(folder.root); val first = f.timers.start(3000).timerId!!
        f.epoch++; val second = f.timers.start(60_000).timerId!!
        f.elapsed += 3000; f.epoch += 3000; f.timers.dispatch(first)
        assertTrue(f.timers.stop().success)
        assertEquals(ChatTimerStatus.RUNNING, f.reopen().records().single { it.id == second }.status)
        assertTrue(f.alerts.active.isEmpty())
        f.timers.stop(all = true)
        assertTrue(f.reopen().records().none { it.status == ChatTimerStatus.RUNNING })
    }

    @Test fun restoreReportsRevokedPermissionsInsteadOfDisplayingAnUnscheduledCountdown() {
        val f = Fixture(folder.root); f.timers.start(60_000)
        f.alarms.enabled = false; f.reopen().restore()
        assertEquals(ChatTimerStatus.FAILED, f.reopen().records().single().status)
        assertTrue(f.alarms.pending.isEmpty())
    }

    @Test fun elapsedStatusQueryCompletesTheRealTimerRatherThanInventingRemainingTime() {
        val f = Fixture(folder.root); f.timers.start(1000)
        f.elapsed += 1000; f.epoch += 1000
        assertEquals("動作中なし", f.timers.status().status)
        assertEquals(1, f.alerts.calls)
    }

    @Test fun spokenRemainingTimeUsesTheSameVisibleSecondAsTheCountdown() {
        val f = Fixture(folder.root); f.timers.start(5000); f.elapsed += 1234
        assertTrue(f.timers.status().message.contains("残り4秒"))
    }

    @Test fun remindersKeepTheInstantAndTitleAcrossClockChangesAndReboots() {
        val f = Fixture(folder.root)
        val due = f.epoch + 90_000_000L
        val request = ChatTimerRequest.Reminder(due, "会社に向かう")
        val result = f.timers.execute(request)
        assertTrue(result.success)
        val id = result.timerId!!
        assertEquals("会社に向かう", f.reopen().records().single().reminderTitle)
        f.epoch += 3_600_000
        f.reopen().restore()
        assertEquals(due, f.alarms.pending[id]!!.deadlineEpochMs)
        f.timers.stop(all = true)
        assertTrue(id in f.alarms.pending)
        f.boot++
        f.reopen().restore()
        assertEquals(due, f.alarms.pending[id]!!.deadlineEpochMs)
        f.epoch = due
        f.reopen().dispatch(id)
        f.timers.dispatch(id)
        assertEquals(1, f.alerts.calls)
        assertTrue(f.alerts.audible.single())
    }

    @Test fun remindersCannotReportSuccessOnDenialOrFailureAndCanBeCancelled() {
        val f = Fixture(folder.root)
        val request = ChatTimerRequest.Reminder(f.epoch + 60_000, "出発")
        f.alerts.enabled = false
        assertFalse(f.timers.execute(request).success)
        f.alerts.enabled = true
        f.alarms.fail = true
        assertFalse(f.timers.execute(request).success)
        assertTrue(f.reopen().records().isEmpty())
        assertTrue(f.alarms.pending.isEmpty())
        f.alarms.fail = false
        val id = f.timers.execute(request).timerId!!
        assertTrue(f.reopen().stop(id))
        f.epoch += 60_000
        f.timers.dispatch(id)
        assertEquals(0, f.alerts.calls)
        assertFalse(f.timers.execute(request).success)
    }

    @Test fun androidAlarmAndPrivateNotificationUseTheRequestedTimeAndTitle() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val alarms = checkNotNull(app.getSystemService(AlarmManager::class.java))
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        var now = System.currentTimeMillis()
        val timers = ChatTimers(app, epoch = { now }, boot = { 1 }, directory = folder.root)
        val due = now + 90_000_000L
        val outcome = timers.execute(ChatTimerRequest.Reminder(due, "会社に向かう"))
        assertTrue(outcome.message, outcome.success)
        assertEquals(due, checkNotNull(alarms.nextAlarmClock).triggerTime)
        now = due
        timers.dispatch(outcome.timerId!!)
        val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
        val notification = manager.activeNotifications.single().notification
        assertEquals(Notification.CATEGORY_REMINDER, notification.category)
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals("会社に向かう", notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(0, notification.flags and Notification.FLAG_INSISTENT)
    }

    private class Fixture(val directory: File) {
        var epoch = 1_800_000_000_000L; var elapsed = 10_000L; var boot = 1
        val alarms = Alarms(); val alerts = Alerts()
        fun reopen() = ChatTimers(RuntimeEnvironment.getApplication(), alarms, alerts, { elapsed }, { epoch }, { boot }, directory)
        val timers = reopen()
    }
    private class Alarms : ChatTimerAlarms {
        var enabled = true; var fail = false
        val pending = linkedMapOf<String, ChatTimerRecord>()
        override fun allowed() = enabled
        override fun register(record: ChatTimerRecord) { pending[record.id] = record; if (fail) error("registration failure") }
        override fun cancel(id: String) { pending.remove(id) }
    }
    private class Alerts : ChatTimerNotifications {
        var enabled = true; var calls = 0
        val active = mutableSetOf<String>(); val audible = mutableListOf<Boolean>()
        override fun allowed() = enabled
        override fun show(record: ChatTimerRecord, audible: Boolean) { calls++; active += record.id; this.audible += audible }
        override fun dismiss(id: String) { active -= id }
        override fun active(id: String) = id in active
    }
}
