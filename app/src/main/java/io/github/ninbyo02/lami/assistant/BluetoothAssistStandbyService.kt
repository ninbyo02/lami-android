package io.github.ninbyo02.lami.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioTrack
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import java.io.Closeable
import java.io.FileDescriptor
import java.io.PrintWriter
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Explicit bounded standby; no silent playback, microphone, or automatic restart. */
class BluetoothAssistStandbyService : Service() {
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val handler by lazy { Handler(mainLooper) }
    private var session: MediaSession? = null
    private var tone: AudioTrack? = null
    private var focus: AudioFocusRequest? = null
    private var confirmationPlayback: Closeable? = null
    private var armed = false
    private var window: BluetoothStandbyWindow? = null
    private var target: AudioDeviceInfo? = null
    private var disconnectedAt: Long? = null
    private val policy = BluetoothAssistKeyPolicy()
    private val audioPolicy = BluetoothStandbyAudioPolicy(SystemClock::elapsedRealtime)
    private val diagnostics = ArrayDeque<String>()
    private var playbackRegistered = false
    private val playbackMonitor = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            if (standbyRunning && armed) audioInterruption()?.let(::end)
        }
    }
    private val monitor = object : Runnable {
        override fun run() {
            if (session == null) return
            val now = SystemClock.elapsedRealtime()
            val reason = when {
                window?.remaining(now) == 0L -> "待機時間が終了しました"
                !isDefaultAssistant() -> "既定アシスタントが変更されました"
                else -> audioInterruption() ?: checkConnection(now)
            }
            if (reason != null) end(reason)
            else {
                remainingMillis = window?.remaining(SystemClock.elapsedRealtime()) ?: 0
                handler.postDelayed(this, 1000)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            end("停止中")
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START || !AssistantPackagePolicy.enabled(packageName, io.github.ninbyo02.lami.BuildConfig.DEBUG)) {
            stopSelf()
            return START_NOT_STICKY
        }
        showNotification()
        if (session != null) return START_NOT_STICKY
        val target = targetDevice()
        record("Outputs=" + audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .joinToString { "${it.type}:${it.productName}:${it.id}" })
        if (target == null || audio.isMusicActive || audio.mode != AudioManager.MODE_NORMAL ||
            !isDefaultAssistant()) {
            end(when {
                target == null -> "Pioneerが接続されていません"
                audio.mode != AudioManager.MODE_NORMAL -> "通話中は待機を開始できません"
                audio.isMusicActive -> "音楽・音声再生中は待機を開始できません"
                else -> "LAMIを既定アシスタントに設定してください"
            })
            return START_NOT_STICKY
        }
        this.target = target
        disconnectedAt = null
        window = BluetoothStandbyWindow(SystemClock.elapsedRealtime(),
            intent.getIntExtra(EXTRA_MINUTES, BluetoothStandbyWindow.DEFAULT_MINUTES))
        remainingMillis = window!!.remaining(SystemClock.elapsedRealtime())
        standbyRunning = true
        AssistantMediaButtonProbe.bluetoothStandbyActive = true
        session = MediaSession(this, "LAMI-Bluetooth-Standby").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val event = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                        ?: return false
                    val eligible = eligible()
                    val result = policy.handle(event, ownsButton())
                    record("key=${event.keyCode} action=${event.action} repeat=${event.repeatCount} " +
                        "device=${event.deviceId}:${event.device?.name} eligible=$eligible " +
                        "consume=${result.consume} shortPress=${result.launch}")
                    if (result.launch && eligible) showConfirmation()
                    return result.consume
                }

                override fun onPlay() {
                    record("Transport play; not an assist trigger")
                }

                override fun onPause() { record("Transport pause; not an assist trigger") }
            }, handler)
            setPlaybackState(PlaybackState.Builder().setActions(
                PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE)
                .setState(PlaybackState.STATE_STOPPED, 0, 0f).build())
            isActive = true
        }
        try {
            playConfirmation(target)
            audio.registerAudioPlaybackCallback(playbackMonitor, handler)
            playbackRegistered = true
            handler.post(monitor)
        } catch (error: Exception) {
            end("確認音を再生できませんでした: ${error.message}")
        }
        return START_NOT_STICKY
    }

    private fun targetDevice(): AudioDeviceInfo? {
        val devices = PioneerBluetoothConnection.mediaOutputs(audio)
        val selected = target ?: return devices.firstOrNull()
        return devices.firstOrNull { it.id == selected.id && PioneerBluetoothConnection.sameMediaDevice(selected, it) }
            ?: devices.singleOrNull { PioneerBluetoothConnection.sameMediaDevice(selected, it) }
    }

    private fun checkConnection(now: Long): String? {
        val current = targetDevice()
        if (current != null) {
            target = current
            if (disconnectedAt != null) {
                disconnectedAt = null
                if (armed) statusText = "待機中"
                record("Pioneer reconnected")
            }
            return null
        }
        val since = disconnectedAt ?: now.also {
            disconnectedAt = it
            statusText = "Pioneerの再接続を待っています"
            record("Pioneer route temporarily unavailable")
        }
        return if (now - since >= RECONNECT_GRACE_MS) "Pioneerの接続が切れました" else null
    }

    private fun isDefaultAssistant(): Boolean = AssistantSystemSettings.isSelected(this)

    private fun assistantActive(): Boolean = HeadsetVolumeAnnouncements.conversationActive ||
        HeadsetVolumeAnnouncements.assistantWorkActive || IntegratedAssistantRequests.state.value.isBusy ||
        WakeWordStandby.playbackUsers.value > 0 || WakeWordStandby.interactiveMicrophoneUsers.value > 0

    private fun audioInterruption(): String? = audioPolicy.interruption(
        audio.isMusicActive, audio.mode, assistantActive(), armed)

    private fun ownsButton(): Boolean = standbyRunning && armed &&
        (window?.remaining(SystemClock.elapsedRealtime()) ?: 0L) > 0L &&
        targetDevice() != null && isDefaultAssistant() &&
        bluetoothStandbyAudioInterruption(audio.isMusicActive, audio.mode, assistantActive(), armed) == null

    private fun eligible(): Boolean = ownsButton() && !assistantActive() && isAssistantInputUnlocked(this) &&
        window?.canLaunch(SystemClock.elapsedRealtime()) == true

    private fun playConfirmation(target: AudioDeviceInfo) {
        statusText = "接続確認中"
        confirmationPlayback = WakeWordStandby.pauseForPlayback()
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ change ->
                if (change < 0) end("Audio focus lost")
            }, handler).build()
        check(audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            "Audio focus denied"
        }
        focus = request
        val rate = 24_000
        val samples = ShortArray(rate / 4) { i ->
            val envelope = min(1.0, min(i, rate / 4 - 1 - i) / 240.0)
            (sin(2 * PI * 660 * i / rate) * 4000 * envelope).toInt().toShort()
        }
        val track = AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.size * 2).build()
        tone = track
        check(track.setPreferredDevice(target)) { "Pioneer routing rejected" }
        track.setVolume(0.25f)
        check(track.write(samples, 0, samples.size) == samples.size) { "Tone write failed" }
        track.play()
        session?.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE)
            .setState(PlaybackState.STATE_PLAYING, 0, 1f).build())
        record("Real confirmation started; preferred=${target.productName}")
        // Only the actual 250-ms sound is PLAYING; standby does not produce audio.
        handler.postDelayed({
            record("Confirmation route=${track.routedDevice?.productName}")
            releaseTone()
            if (session != null) {
                session?.setPlaybackState(PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE)
                    .setState(PlaybackState.STATE_PAUSED, 250, 0f).build())
                handler.postDelayed({
                    if (session != null && standbyRunning) {
                        armed = true
                        statusText = "待機中"
                        record("Armed; no audio playback or CPU wake lock")
                        showNotification()
                    }
                }, 500)
            }
        }, 500)
    }

    private fun releaseTone() {
        try {
            tone?.let { runCatching { it.stop() }; it.release() }
            tone = null
            focus?.let { audio.abandonAudioFocusRequest(it) }
            focus = null
        } finally {
            confirmationPlayback?.close()
            confirmationPlayback = null
        }
    }

    private fun showConfirmation() {
        window?.launched(SystemClock.elapsedRealtime())
        // Audio output presence and a matching KeyEvent pair cannot authenticate
        // the physical sender. A media session controller can also send key pairs.
        record("Voice input confirmation requested: short media press")
        try {
            startActivity(Intent(this, BluetoothAssistSetupActivity::class.java)
                .putExtra(BluetoothAssistSetupActivity.EXTRA_CONFIRM_VOICE_INPUT, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP))
        } catch (error: Exception) {
            end("LAMIを開けませんでした: ${error.message}")
        }
    }

    private fun end(reason: String) {
        armed = false
        standbyRunning = false
        remainingMillis = 0
        statusText = reason
        record(reason)
        stopSelf()
    }

    private fun showNotification() {
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(
            CHANNEL, "LAMI Bluetooth待機", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 51,
            Intent(this, javaClass).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val setup = PendingIntent.getActivity(this, 52,
            Intent(this, BluetoothAssistSetupActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        startForeground(51, Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("LAMI Bluetooth待機")
            .setContentText("Pioneer / ${window?.minutes ?: BluetoothStandbyWindow.DEFAULT_MINUTES}分・音声入力は画面で確認")
            .setContentIntent(setup).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build()).build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    private fun record(value: String) {
        if (diagnostics.size == 64) diagnostics.removeFirst()
        diagnostics.addLast("${SystemClock.elapsedRealtime()} $value")
        openFileOutput("bluetooth-assist-buttons.txt", MODE_PRIVATE).bufferedWriter().use { writer ->
            diagnostics.forEach(writer::appendLine)
        }
    }

    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>) {
        writer.println("BluetoothStandby armed=$armed remainingMs=${window?.remaining(SystemClock.elapsedRealtime())}")
        diagnostics.forEach(writer::println)
    }

    override fun onDestroy() {
        armed = false
        standbyRunning = false
        remainingMillis = 0
        AssistantMediaButtonProbe.bluetoothStandbyActive = false
        if (playbackRegistered) audio.unregisterAudioPlaybackCallback(playbackMonitor)
        handler.removeCallbacksAndMessages(null)
        releaseTone()
        session?.release()
        session = null
        if (statusText == "待機中" || statusText == "接続確認中" || statusText == "Pioneerの再接続を待っています") {
            statusText = "停止中"
            record("Stopped")
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "io.github.ninbyo02.lami.assistant.BLUETOOTH_STANDBY_START"
        const val ACTION_STOP = "io.github.ninbyo02.lami.assistant.BLUETOOTH_STANDBY_STOP"
        const val EXTRA_MINUTES = "standby_minutes"
        private const val CHANNEL = "lami_bluetooth_standby"
        private const val RECONNECT_GRACE_MS = 60_000L
        private val mutableStandbyRunning = MutableStateFlow(false)
        internal val standbyRunningFlow = mutableStandbyRunning.asStateFlow()
        var standbyRunning: Boolean
            get() = mutableStandbyRunning.value
            private set(value) { mutableStandbyRunning.value = value }
        @Volatile var remainingMillis = 0L
            private set
        @Volatile var statusText = "停止中"
            private set
    }
}
