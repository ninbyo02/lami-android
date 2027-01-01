package io.github.ninbyo02.lami.branding

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import androidx.annotation.DrawableRes

/** The launcher component state is also the source of truth for every LAMI notification. */
internal object LamiNotificationIcons {
    @DrawableRes
    fun smallIcon(context: Context): Int =
        (LauncherIconController.forContext(context).selected() ?: LauncherIcon.OFFICIAL).notificationSmallIcon

    /**
     * Repost only existing notifications with their original ID/tag, content, actions and channel.
     * Do not reset an alerting timer: updating FLAG_INSISTENT can interrupt the ongoing alarm.
     * Do not extend expiring notifications or re-alert for a cosmetic icon change.
     */
    fun refreshActive(context: Context, selection: LauncherIcon) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val icon = selection.notificationSmallIcon
        // Read each record again before posting, rather than recreating a dismissed notification.
        for (record in manager.activeNotifications) {
            if (record.packageName != context.packageName) continue
            val current = manager.activeNotifications.firstOrNull { it.key == record.key } ?: continue
            val notification = current.notification
            val previous = notification.smallIcon
            if (previous?.type == Icon.TYPE_RESOURCE &&
                previous.resPackage == context.packageName && previous.resId == icon) continue
            if (notification.flags and Notification.FLAG_INSISTENT != 0) continue
            val timeout = remainingTimeout(notification.timeoutAfter, current.postTime, System.currentTimeMillis())
            if (timeout == null) continue
            val updated = Notification.Builder.recoverBuilder(context, notification.clone())
                .setSmallIcon(icon)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(timeout)
                .build()
            manager.notify(current.tag, current.id, updated)
        }
    }

    /** Null means the notification has already reached its original timeout. Zero means no timeout. */
    internal fun remainingTimeout(timeout: Long, postedAt: Long, now: Long): Long? {
        if (timeout <= 0) return 0L
        val elapsed = (now - postedAt).coerceAtLeast(0)
        return (timeout - elapsed).takeIf { it > 0 }
    }
}
