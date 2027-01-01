package io.github.ninbyo02.lami.asr.platform.sva

import io.github.ninbyo02.lami.branding.LamiNotificationIcons
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import io.github.ninbyo02.lami.sva.adb.LocalAdb
import io.github.ninbyo02.lami.sva.adb.LocalAdbDiscovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Keeps the pairing-code reply available while Android's wireless debugging dialog is open. */
class SvaAdbPairingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var discovery: Job? = null
    private var active = false
    private var pairing = false
    private var pairingPort = 0

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "LAMI DSPのペア設定", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> if (!active) {
                active = true
                startForeground(NOTIFICATION, inputNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
                discovery = scope.launch {
                    try {
                        withTimeoutOrNull(140_000L) {
                            LocalAdbDiscovery.ports(this@SvaAdbPairingService, LocalAdbDiscovery.Service.PAIRING).collect {
                                pairingPort = it
                                if (!pairing) show(inputNotification())
                            }
                        }
                        if (!pairing) finish("ペア設定の時間が経過しました", "LAMIからペア設定をもう一度開始してください。")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        // The notification also accepts the port shown by Android's pairing dialog.
                        Log.w("LamiSva", "pairing_discovery_failed", failure)
                    }
                }
            }
            REPLY -> if (active && !pairing) {
                val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(INPUT)?.toString().orEmpty()
                val parts = reply.trim().split(Regex("\\s+"))
                val port = if (parts.size == 2) parts[0].toIntOrNull() else pairingPort
                val code = parts.lastOrNull().orEmpty()
                if (parts.size !in 1..2 || port == null || port !in 1..65535 ||
                    code.length != 6 || code.any { it !in '0'..'9' }) {
                    show(inputNotification("ポート番号と6桁のコードを確認してください。"))
                } else {
                    pairing = true
                    discovery?.cancel()
                    show(base("LAMI DSPをペア設定中", "ワイヤレスデバッグに接続しています。", ongoing = true).build())
                    scope.launch {
                        try {
                            LocalAdb.pair(applicationContext, port, code)
                            SvaWakeWordStore.changed()
                            try {
                                SvaLocalShell.start(applicationContext)
                                finish("LAMI DSP接続完了", "LAMIの省電力DSP待機を利用できます。")
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                Log.w("LamiSva", "local_shell_start_after_pairing_failed", failure)
                                finish("LAMI DSPのペア設定完了", "LAMIに戻り、DSP接続を開始してください。")
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            Log.w("LamiSva", "local_adb_pairing_failed", failure)
                            finish("LAMI DSPのペア設定に失敗しました", "ワイヤレスデバッグを確認し、もう一度お試しください。")
                        } catch (failure: LinkageError) {
                            Log.w("LamiSva", "local_adb_unavailable", failure)
                            finish("LAMI DSPのペア設定に失敗しました", "端末でADB接続を初期化できませんでした。")
                        }
                    }
                }
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun inputNotification(error: String? = null): Notification {
        val reply = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(REPLY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, javaClass).setAction(STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val hint = if (pairingPort > 0) "6桁のペア設定コード" else "ポート番号 6桁のコード"
        val input = RemoteInput.Builder(INPUT).setLabel(hint).build()
        val instruction = if (pairingPort > 0) "Androidの設定に表示される6桁のペア設定コードを入力してください。"
            else "ワイヤレスデバッグでコードによるペア設定を開いてください。ポート番号と6桁コードを空白で区切って入力できます。"
        return base("LAMI DSPのペア設定", error ?: instruction, ongoing = true)
            .addAction(Notification.Action.Builder(null, "コードを入力", reply).addRemoteInput(input).build())
            .addAction(Notification.Action.Builder(null, "キャンセル", stop).build())
            .build()
    }

    private fun base(title: String, text: String, ongoing: Boolean): Notification.Builder =
        Notification.Builder(this, CHANNEL).setSmallIcon(LamiNotificationIcons.smallIcon(this))
            .setContentTitle(title).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true).setOngoing(ongoing).setAutoCancel(!ongoing)

    private fun show(notification: Notification) {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification)
        }
    }

    private fun finish(title: String, text: String) {
        active = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        show(base(title, text, ongoing = false).build())
        stopSelf()
    }

    override fun onTimeout(startId: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        active = false
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "lami_sva_adb_pairing"
        private const val NOTIFICATION = 7319
        private const val START = "start_pairing"
        private const val REPLY = "pairing_code"
        private const val STOP = "stop_pairing"
        private const val INPUT = "code"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, SvaAdbPairingService::class.java).setAction(START))
        }
    }
}
