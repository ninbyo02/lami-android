package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.tts.QwenBenchmarkForeground
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** A real Android alarm, a background notification and its actual stop PendingIntent. */
class ChatTimerAlarmInstrumentedTest {
    @Test fun timerNotifiesWhileHomeIsInBackgroundAndTheNotificationStopActionWorks() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realChatTimer") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val manager = context.getSystemService(NotificationManager::class.java)!!
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(context.getSystemService(AlarmManager::class.java)!!.canScheduleExactAlarms())
        val timers = ChatTimers(context)
        val foreground = QwenBenchmarkForeground.launch(context)
        var first: String? = null; var cancelled: String? = null
        val report = JSONObject()
        try {
            val started = timers.start(3000)
            assertTrue(started.message, started.success)
            val timerId = checkNotNull(started.timerId)
            first = timerId
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME"))
                .use { it.readBytes() }
            withTimeout(12_000) {
                while (timers.records().single { it.id == timerId }.status != ChatTimerStatus.FINISHED) delay(50)
                while (manager.activeNotifications.none { it.tag == AndroidChatTimerNotifications.tag(timerId) }) delay(50)
            }
            val notification = manager.activeNotifications.single { it.tag == AndroidChatTimerNotifications.tag(timerId) }.notification
            assertEquals(Notification.CATEGORY_ALARM, notification.category)
            assertTrue(notification.flags and Notification.FLAG_INSISTENT != 0)
            val channel = manager.getNotificationChannel(AndroidChatTimerNotifications.CHANNEL)!!
            assertNotNull(channel.sound)
            assertEquals(AudioAttributes.USAGE_ALARM, channel.audioAttributes.usage)
            notification.actions.single().actionIntent.send()
            withTimeout(5000) {
                while (timers.records().single { it.id == timerId }.status != ChatTimerStatus.DISMISSED ||
                    manager.activeNotifications.any { it.tag == AndroidChatTimerNotifications.tag(timerId) }) delay(50)
            }
            val second = timers.start(2000)
            assertTrue(second.success)
            val cancelledId = checkNotNull(second.timerId)
            cancelled = cancelledId
            timers.stop(cancelledId)
            delay(2500)
            assertEquals(ChatTimerStatus.CANCELLED, timers.records().single { it.id == cancelledId }.status)
            assertFalse(manager.activeNotifications.any { it.tag == AndroidChatTimerNotifications.tag(cancelledId) })
            report.put("system_alarm_fired_in_background", true).put("alarm_channel_sound_configured", true)
                .put("notification_stop_action_worked", true).put("cancelled_alarm_did_not_notify", true).put("passed", true)
            instrumentation.sendStatus(0, Bundle().apply { putString("real_chat_timer_report", report.toString()) })
        } finally {
            first?.let { runCatching { timers.stop(it) }; manager.cancel(AndroidChatTimerNotifications.tag(it), 1) }
            cancelled?.let { runCatching { timers.stop(it) }; manager.cancel(AndroidChatTimerNotifications.tag(it), 1) }
            context.getExternalFilesDir(null)!!.resolve("real-chat-timer-report.json").writeText(report.toString(2))
            foreground.close()
        }
    }
}
