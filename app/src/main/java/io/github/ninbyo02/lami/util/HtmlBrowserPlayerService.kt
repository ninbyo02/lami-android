package io.github.ninbyo02.lami.util

import io.github.ninbyo02.lami.branding.LamiNotificationIcons
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ServiceCompat
import io.github.ninbyo02.lami.MainActivity

/** Keeps each isolated HTML session available for reload in the user's browser. */
class HtmlBrowserPlayerService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val expire = Runnable { stopPlayer() }
    private var stopping = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopPlayer(); return START_NOT_STICKY }
        stopping = false
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "HTMLのブラウザ実行", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(LamiNotificationIcons.smallIcon(this)).setContentTitle("HTMLをブラウザで実行中")
            .setContentText("実行を止めるにはブラウザのタブを閉じてください。終了すると再読み込みにはLAMIからの起動が必要です。")
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "終了", stop).build()).build()
        ServiceCompat.startForeground(this, NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        handler.removeCallbacks(expire)
        handler.postDelayed(expire, 6 * 60 * 60 * 1_000L)
        return START_NOT_STICKY
    }

    private fun stopPlayer() {
        stopping = true
        handler.removeCallbacks(expire)
        HtmlBrowserPlayer.close()
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(expire)
        // An explicit stop already closed its sessions. If a new execution
        // started while this service was stopping, leave its new server alive.
        if (!stopping) HtmlBrowserPlayer.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "html_browser_player"
        private const val NOTIFICATION = 8721
        const val ACTION_STOP = "io.github.ninbyo02.lami.STOP_HTML_PLAYER"
    }
}
