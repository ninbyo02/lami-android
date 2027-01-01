package io.github.ninbyo02.lami.branding

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import io.github.ninbyo02.lami.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LamiNotificationIconsTest {
    private lateinit var app: Application
    private lateinit var manager: NotificationManager

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("brand-test", "Brand test", NotificationManager.IMPORTANCE_LOW))
    }

    @Test fun bothSelectionsHaveDistinctMonochromeResources() {
        assertEquals(R.drawable.ic_notification_lami, LauncherIcon.OFFICIAL.notificationSmallIcon)
        assertEquals(R.drawable.ic_notification_lami_origin, LauncherIcon.ORIGIN.notificationSmallIcon)
        assertEquals(R.drawable.ic_notification_lami, LamiNotificationIcons.smallIcon(app))
    }

    @Test fun updatesExistingNotificationWithOriginalIdentityAndActions() {
        val action = PendingIntent.getBroadcast(app, 10, Intent("test.stop").setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(app, "brand-test")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("待機中")
            .setContentText("通知内容")
            .setContentIntent(action)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", action).build())
            .build()
        manager.notify("standby", 42, notification)
        LamiNotificationIcons.refreshActive(app, LauncherIcon.ORIGIN)
        val updated = manager.activeNotifications.single()
        assertEquals("standby", updated.tag)
        assertEquals(42, updated.id)
        assertEquals(R.drawable.ic_notification_lami_origin, updated.notification.smallIcon.resId)
        assertEquals("brand-test", updated.notification.channelId)
        assertEquals("待機中", updated.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("通知内容", updated.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(action, updated.notification.contentIntent)
        assertEquals(action, updated.notification.actions.single().actionIntent)
        assertTrue(updated.notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(updated.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        LamiNotificationIcons.refreshActive(app, LauncherIcon.OFFICIAL)
        assertEquals(R.drawable.ic_notification_lami, manager.activeNotifications.single().notification.smallIcon.resId)
    }

    @Test fun doesNotInterruptInsistentAlarmOrRecreateDismissedNotification() {
        val ringing = Notification.Builder(app, "brand-test")
            .setSmallIcon(R.drawable.ic_notification_lami)
            .setCategory(Notification.CATEGORY_ALARM)
            .setTimeoutAfter(60_000)
            .build().apply { flags = flags or Notification.FLAG_INSISTENT }
        manager.notify("alarm", 1, ringing)
        val dismissed = Notification.Builder(app, "brand-test").setSmallIcon(R.drawable.ic_notification_lami).build()
        manager.notify("dismissed", 2, dismissed)
        manager.cancel("dismissed", 2)
        LamiNotificationIcons.refreshActive(app, LauncherIcon.ORIGIN)
        val current = manager.activeNotifications.single()
        assertEquals("alarm", current.tag)
        assertEquals(R.drawable.ic_notification_lami, current.notification.smallIcon.resId)
        assertTrue(current.notification.flags and Notification.FLAG_INSISTENT != 0)
    }

    @Test fun notificationUpdateCannotExtendItsTimeout() {
        assertEquals(0L, LamiNotificationIcons.remainingTimeout(0, 100, 500))
        assertEquals(400L, LamiNotificationIcons.remainingTimeout(500, 100, 200))
        assertEquals(500L, LamiNotificationIcons.remainingTimeout(500, 100, 90))
        assertNull(LamiNotificationIcons.remainingTimeout(500, 100, 600))
    }
}
