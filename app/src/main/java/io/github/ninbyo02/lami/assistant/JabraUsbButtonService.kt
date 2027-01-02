package io.github.ninbyo02.lami.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import io.github.ninbyo02.lami.branding.LamiNotificationIcons
import java.io.FileDescriptor
import java.io.PrintWriter
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.roundToInt

/** Explicit opt-in for the verified Jabra HID interface; never claims USB audio. */
class JabraUsbButtonService : Service() {
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val usbManager by lazy { getSystemService(UsbManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var reader: UsbReader? = null
    private var latestStartId = 0
    private val diagnostics by lazy { ButtonDiagnosticLog.forFile(this, "jabra-usb-buttons.txt") }
    private val policy = JabraAssistKeyPolicy()
    private val centerPolicy = JabraUsbCenterPolicy()
    private var lastCenterLaunchAtMs = -1L
    private val volumePolicy = JabraUsbVolumePolicy()
    private var lastVolumeCommandAtMs = -1L
    private val downTimes = mutableMapOf<Int, Long>()
    private val consumed = mutableSetOf<Int>()
    private var modeListenerRegistered = false
    private val modeListener = AudioManager.OnModeChangedListener { mode -> reader?.onAudioModeChanged(mode) }
    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return
            reader?.takeIf { it.deviceName == device.deviceName }?.onDetach()
        }
    }

    private class UsbReader {
        @Volatile var running = true
            private set
        @Volatile var thread: Thread? = null
        @Volatile var deviceName: String? = null
        @Volatile var detached = false
            private set
        @Volatile private var pauseRequested = false
        private val audioModeSignal = Semaphore(0)
        val readRequested get() = running && !pauseRequested

        fun canRead(mode: Int): Boolean {
            if (mode != AudioManager.MODE_NORMAL) pauseRequested = true
            return readRequested
        }

        fun onAudioModeChanged(mode: Int) {
            if (mode != AudioManager.MODE_NORMAL) pauseRequested = true
            audioModeSignal.release()
        }

        fun onDetach() {
            detached = true
            stop()
        }

        fun stop() {
            running = false
            audioModeSignal.release()
        }

        fun awaitNormalMode(audio: AudioManager, checkDevice: () -> Unit) {
            while (running && audio.mode != AudioManager.MODE_NORMAL) {
                checkDevice()
                audioModeSignal.tryAcquire(1, TimeUnit.SECONDS)
                audioModeSignal.drainPermits()
            }
            pauseRequested = false
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerReceiver(detachReceiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED), RECEIVER_NOT_EXPORTED)
        // The reader also checks the current mode, including on platforms without this callback.
        modeListenerRegistered = runCatching { audio.addOnModeChangedListener(mainExecutor, modeListener) }
            .onFailure { record("Audio mode callback unavailable: ${it.javaClass.simpleName}") }
            .isSuccess
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_STOP -> stopReader(startId)
            ACTION_START -> {
                if (AssistantPackagePolicy.enabled(packageName, io.github.ninbyo02.lami.BuildConfig.DEBUG) &&
                    AssistantSystemSettings.isSelected(this)) {
                    startReader()
                } else {
                    stopReader(startId)
                }
            }
            else -> if (reader == null) stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    private fun stopReader(startId: Int) {
        val current = reader
        if (current == null) {
            stopSelfResult(startId)
        } else {
            current.stop()
        }
    }

    private fun startReader() {
        if (reader?.running == true) return
        notifications.createNotificationChannel(NotificationChannel(
            CHANNEL, "Jabra USB", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION_ID, buttonNotification("ボタン待機中"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)

        val next = UsbReader()
        reader = next
        usbExecutor.execute {
            next.thread = Thread.currentThread()
            try {
                if (next.running) readButtons(next)
            } finally {
                next.stop()
                next.thread = null
                mainHandler.post {
                    if (reader === next) {
                        reader = null
                        stopSelfResult(latestStartId)
                    }
                }
            }
        }
    }

    private fun buttonNotification(text: String): Notification {
        val stop = PendingIntent.getService(this, 2,
            Intent(this, javaClass).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val setup = PendingIntent.getActivity(this, 3,
            Intent(this, JabraUsbSetupActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(LamiNotificationIcons.smallIcon(this))
            .setContentTitle("LAMI Jabra USB")
            .setContentText(text)
            .setContentIntent(setup).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "待機を停止", stop).build()).build()
    }

    private fun updateNotification(current: UsbReader, text: String) {
        mainHandler.post {
            if (reader === current && current.running) {
                notifications.notify(NOTIFICATION_ID, buttonNotification(text))
            }
        }
    }

    private fun readButtons(current: UsbReader) {
        statusText = "Connecting"
        try {
            val target = usbManager.deviceList.values.single {
                isJabraAssistDevice(it.vendorId, it.productId)
            }
            current.deviceName = target.deviceName
            while (current.running) {
                if (!current.canRead(audio.mode)) {
                    if (!current.running) break
                    statusText = STATUS_PAUSED_FOR_AUDIO
                    updateNotification(current, "ボタン待機を一時停止中")
                    record("Paused for audio mode; system HID restored")
                    current.awaitNormalMode(audio) { requireStandbyDevice(target) }
                    if (!current.running) break
                    record("Resuming after audio mode returned to normal")
                }
                val device = requireStandbyDevice(target)
                statusText = "Connecting"
                try {
                    readUsbButtons(current, device)
                } finally {
                    resetButtons()
                }
            }
            check(!current.detached) { "USB disconnected" }
            record("Disconnected; system HID restored")
            statusText = "Disconnected"
        } catch (error: Exception) {
            current.stop()
            statusText = "Stopped: ${error.message}"
            record(statusText)
        }
    }

    private fun resetButtons() {
        // Return any forwarded key to the system when relinquishing the interface.
        downTimes.toMap().forEach { (code, time) ->
            if (code !in consumed && code != KeyEvent.KEYCODE_VOLUME_DOWN &&
                code != KeyEvent.KEYCODE_VOLUME_UP) runCatching { forward(code, false, time) }
        }
        downTimes.clear()
        consumed.clear()
        policy.reset()
        centerPolicy.reset()
        centerMusicReserved = false
        volumePolicy.reset()
        lastCenterLaunchAtMs = -1L
        lastVolumeCommandAtMs = -1L
    }

    private fun requireStandbyDevice(target: UsbDevice): UsbDevice {
        check(AssistantSystemSettings.isSelected(this)) { "Default assistant changed: restoring system HID" }
        val device = checkNotNull(usbManager.deviceList[target.deviceName]
            ?.takeIf { isJabraAssistDevice(it.vendorId, it.productId) }) { "USB disconnected" }
        check(usbManager.hasPermission(device)) { "USB permission required" }
        return device
    }

    private fun readUsbButtons(current: UsbReader, target: UsbDevice) {
        val intf = (0 until target.interfaceCount).map(target::getInterface)
            .single { it.id == 3 && it.interfaceClass == UsbConstants.USB_CLASS_HID }
        val endpoint = (0 until intf.endpointCount).map(intf::getEndpoint).single {
            it.address == 0x81 && it.type == UsbConstants.USB_ENDPOINT_XFER_INT
        }
        if (!current.canRead(audio.mode)) return

        val inputs = ArrayList<UsbRequest>(2)
        var claimed = false
        var readFailed = false
        val connection = checkNotNull(usbManager.openDevice(target)) { "USB open failed" }
        try {
            claimed = connection.claimInterface(intf, true)
            check(claimed) { "USB claim failed" }
            if (!current.canRead(audio.mode)) return
            val descriptor = ByteArray(4096)
            val count = connection.controlTransfer(0x81, 0x06, 0x2200, intf.id,
                descriptor, descriptor.size, 1500)
            check(count > 0 && matchesJabraDescriptor(descriptor.copyOf(count))) {
                "Unverified HID descriptor"
            }
            if (!current.canRead(audio.mode)) return
            repeat(2) {
                val input = UsbRequest()
                inputs.add(input)
                check(input.initialize(connection, endpoint)) { "USB request failed" }
            }
            val decoder = JabraUsbReports()
            val buffers = inputs.associateWith { ByteBuffer.allocateDirect(endpoint.maxPacketSize) }
            inputs.forEach { check(it.queue(buffers.getValue(it))) { "USB queue failed" } }
            if (!current.canRead(audio.mode)) return
            record("Connected verified HID 3; USB audio unchanged")
            statusText = "Connected"
            updateNotification(current, "ボタン待機中")
            while (current.canRead(audio.mode)) {
                check(AssistantSystemSettings.isSelected(this)) { "Default assistant changed: restoring system HID" }
                val completed = try {
                    // A bounded wait lets the reader observe a stop and cancel its own requests.
                    connection.requestWait(1000)
                } catch (_: TimeoutException) {
                    if (current.running) {
                        check(target.deviceName in usbManager.deviceList) { "USB disconnected" }
                    }
                    continue
                }
                if (!current.readRequested) break
                val buffer = checkNotNull(buffers[completed]) { "USB disconnected" }
                val bytes = ByteArray(buffer.position())
                buffer.flip()
                buffer.get(bytes)
                // Re-arm promptly to retain the 2-ms release pulse.
                buffer.clear()
                check(checkNotNull(completed).queue(buffer)) { "USB requeue failed" }
                record("report=${bytes.toHexString()}")
                // Call controls remain with the system outside this media-only prototype.
                if (!current.canRead(audio.mode)) break
                check(AssistantSystemSettings.isSelected(this)) { "Default assistant changed: restoring system HID" }
                for (key in decoder.decode(bytes)) dispatch(key)
            }
        } catch (error: Exception) {
            readFailed = true
            current.stop()
            throw error
        } finally {
            try {
                inputs.forEach { input ->
                    runCatching { input.cancel() }
                        .onFailure { record("USB request cancel failed: ${it.message}") }
                    runCatching { input.close() }
                        .onFailure { record("USB request close failed: ${it.message}") }
                }
                if (claimed) {
                    val released = connection.releaseInterface(intf)
                    // Report a release error only when the read succeeded and the device is still attached.
                    check(released || readFailed || target.deviceName !in usbManager.deviceList) {
                        "HID release failed"
                    }
                }
            } finally {
                connection.close()
            }
        }
    }

    private fun dispatch(key: JabraUsbKey) {
        val now = SystemClock.uptimeMillis()
        val time = if (key.down) now.also { downTimes[key.code] = it }
            else downTimes[key.code] ?: now
        val elapsed = SystemClock.elapsedRealtime()
        val busy = HeadsetVolumeAnnouncements.conversationActive ||
            HeadsetVolumeAnnouncements.assistantWorkActive || IntegratedAssistantRequests.state.value.isBusy
        val volumeEligible = HeadsetVolumeAnnouncements.chatForeground &&
            audio.mode == AudioManager.MODE_NORMAL && (busy || acceptsIdleHeadsetInput(
                audio.isMusicActive, busy, HeadsetVolumeAnnouncements.lastVolumeSpeechEndMs, elapsed))
        val volumeResult = volumePolicy.handle(key.code, key.down, volumeEligible,
            busy || (lastVolumeCommandAtMs >= 0 && elapsed - lastVolumeCommandAtMs < 300L),
            audio.getStreamVolume(AudioManager.STREAM_MUSIC),
            audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        if (volumeResult.consume) {
            volumeResult.target?.let { target ->
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                val actual = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val percent = (actual * 100.0 / max).roundToInt().coerceIn(0, 100)
                val lastFeedback = maxOf(lastVolumeCommandAtMs,
                    HeadsetVolumeAnnouncements.lastVolumeSpeechEndMs)
                val followUp = lastVolumeCommandAtMs >= 0 && elapsed - lastFeedback in 0L..4_999L
                lastVolumeCommandAtMs = elapsed
                HeadsetVolumeAnnouncements.publish(HeadsetVolumeAnnouncement(percent, elapsed,
                    if (followUp) HeadsetVolumeFeedbackPhase.SETTLED else HeadsetVolumeFeedbackPhase.NORMAL))
                record("LAMI volume key=${key.code} target=$target actual=$actual percent=$percent followUp=$followUp")
            }
            record("LAMI volume key=${key.code} down=${key.down} blocked=$busy consume=true")
            if (!key.down) downTimes.remove(key.code)
            return
        }
        val assistantSelected = AssistantSystemSettings.isSelected(this)
        val eligible = assistantSelected &&
            !audio.isMusicActive && audio.mode == AudioManager.MODE_NORMAL
        if (key.code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            val event = KeyEvent(time, now,
                if (key.down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, key.code, 0)
            val externalMusic = audio.isMusicActive && !busy &&
                elapsed - HeadsetVolumeAnnouncements.lastVolumeSpeechEndMs >= 600L
            val result = centerPolicy.handle(event,
                assistantSelected &&
                    audio.mode == AudioManager.MODE_NORMAL && (!audio.isMusicActive || busy),
                externalMusic,
                !busy && (lastCenterLaunchAtMs < 0 || elapsed - lastCenterLaunchAtMs >= 1500L))
            centerMusicReserved = centerPolicy.musicReserved
            record("Center down=${key.down} eligible=$eligible busy=$busy " +
                "musicReserved=$centerMusicReserved consume=${result.consume} launch=${result.launch}")
            if (key.down && result.consume) consumed.add(key.code)
            if (!result.consume) forward(key.code, key.down, time)
            if (result.launch) {
                lastCenterLaunchAtMs = elapsed
                record("Assist launch; source=Jabra center")
                AssistantLauncher.launchAssist(this)
            }
            if (!key.down) {
                downTimes.remove(key.code)
                consumed.remove(key.code)
            }
            return
        }
        val result = policy.handle(key.code,
            if (key.down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,
            0, 0, time, now, false, eligible)
        if (key.down && result.consume) consumed.add(key.code)
        if (!result.consume) forward(key.code, key.down, time)
        if (result.launch) {
            record("Assist launch; musicActive=${audio.isMusicActive}")
            AssistantLauncher.launchAssist(this)
        }
        if (!key.down) {
            downTimes.remove(key.code)
            consumed.remove(key.code)
        }
    }

    private fun forward(code: Int, down: Boolean, time: Long) {
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP) {
            if (down) audio.adjustSuggestedStreamVolume(
                if (code == KeyEvent.KEYCODE_VOLUME_DOWN) AudioManager.ADJUST_LOWER else AudioManager.ADJUST_RAISE,
                AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI)
        } else audio.dispatchMediaKeyEvent(KeyEvent(time, SystemClock.uptimeMillis(),
            if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, code, 0))
        record("Forward key=$code down=$down")
    }

    private fun record(value: String) = diagnostics.record(value)

    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>) {
        val current = reader
        writer.println("JabraUsb running=${current?.running == true}")
        diagnostics.snapshot().forEach(writer::println)
        current?.thread?.let { thread ->
            writer.println("Reader state=${thread.state}")
            thread.stackTrace.take(12).forEach { writer.println("  $it") }
        }
    }

    override fun onDestroy() {
        reader?.stop()
        reader = null
        if (modeListenerRegistered) audio.removeOnModeChangedListener(modeListener)
        unregisterReceiver(detachReceiver)
        super.onDestroy()
    }

    companion object {
        @Volatile var statusText = "Disconnected"
            private set
        @Volatile var centerMusicReserved = false
            private set
        const val ACTION_START = "io.github.ninbyo02.lami.assistant.JABRA_USB_START"
        const val ACTION_STOP = "io.github.ninbyo02.lami.assistant.JABRA_USB_STOP"
        internal const val STATUS_PAUSED_FOR_AUDIO = "Paused for audio mode"
        private const val CHANNEL = "jabra_usb"
        private const val NOTIFICATION_ID = 42
        // A new Service instance must also wait for the old reader to close its USB connection.
        private val usbExecutor = Executors.newSingleThreadExecutor { Thread(it, "LamiJabraUsb") }
    }
}
