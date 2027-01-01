package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.branding.LamiNotificationIcons
import android.app.Activity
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
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/** Own the single-use Android screen projection and microphone foreground-service lifetime. */
internal class ScreenConversationService : Service() {
    private var sessionId: Long? = null
    private var projection: MediaProjection? = null
    private val main = Handler(Looper.getMainLooper())
    private var workerThread: HandlerThread? = null
    private var worker: Handler? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var receiverRegistered = false
    @Volatile private var closing = false

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) endSession()
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            endSession()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            val id = sessionId ?: return
            if (closing || width <= 0 || height <= 0) return
            worker?.post {
                if (!closing) captureOrEnd(id) { resize(id, width, height) }
            }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            sessionId?.let { ScreenConversationShare.setContentVisible(it, isVisible) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getLongExtra(EXTRA_SESSION, 0L) ?: 0L
        if (intent?.action == ACTION_STOP) {
            if (sessionId == id) endSession()
            else if (sessionId == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START || ScreenConversationShare.state.value.sessionId != id) {
            if (sessionId == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (sessionId != null) {
            if (sessionId != id) {
                ScreenConversationShare.finish(id, "前の画面共有を終了しています。もう一度お試しください。")
                stopSelf()
            }
            return START_NOT_STICKY
        }
        sessionId = id
        val consent = intent.getParcelableExtra(EXTRA_CONSENT, Intent::class.java)
        if (consent == null) {
            endSession("画面共有の許可を確認できませんでした。")
            return START_NOT_STICKY
        }
        try {
            val notifications = getSystemService(NotificationManager::class.java)
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, "画面共有ライブ会話", NotificationManager.IMPORTANCE_LOW))
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID,
                Notification.Builder(this, CHANNEL)
                    .setSmallIcon(LamiNotificationIcons.smallIcon(this))
                    .setContentTitle("ラミィと画面共有中")
                    .setContentText("小窓で会話しながら、端末の画面を認識します。")
                    .setOngoing(true)
                    .setCategory(Notification.CATEGORY_SERVICE)
                    .addAction(Notification.Action.Builder(null, "共有を終了", stopAction(this, id)).build())
                    .build(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
            ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
            if (!getSystemService(PowerManager::class.java).isInteractive) {
                endSession()
                return START_NOT_STICKY
            }
            val manager = getSystemService(MediaProjectionManager::class.java)
            val activeProjection = manager.getMediaProjection(Activity.RESULT_OK, consent)
                ?: throw IllegalStateException("No screen projection")
            projection = activeProjection
            activeProjection.registerCallback(projectionCallback, main)
            val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            val thread = HandlerThread("lami-screen-conversation").also { it.start() }
            workerThread = thread
            worker = Handler(thread.looper).also { handler ->
                handler.post {
                    if (closing) return@post
                    captureOrEnd(id) {
                        val imageReader = newReader(bounds.width(), bounds.height())
                        reader = imageReader
                        display = activeProjection.createVirtualDisplay(
                            "LAMI screen conversation", imageReader.width, imageReader.height,
                            resources.displayMetrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            imageReader.surface, null, null,
                        ) ?: throw IllegalStateException("No virtual display")
                        ScreenConversationShare.markReady(id)
                        handler.post { sample(id) }
                    }
                }
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not start screen projection", failure)
            endSession("画面共有を開始できませんでした。もう一度共有を許可してください。")
        }
        return START_NOT_STICKY
    }

    private fun newReader(width: Int, height: Int): ImageReader {
        val scale = minOf(1.0, MAX_EDGE.toDouble() / maxOf(width, height).coerceAtLeast(1))
        return ImageReader.newInstance(
            (width * scale).roundToInt().coerceAtLeast(1),
            (height * scale).roundToInt().coerceAtLeast(1),
            PixelFormat.RGBA_8888, 3,
        )
    }

    private fun resize(id: Long, width: Int, height: Int) {
        val activeDisplay = display ?: return
        val replacement = newReader(width, height)
        val previous = reader
        if (previous?.width == replacement.width && previous.height == replacement.height) {
            replacement.close()
            return
        }
        ScreenConversationShare.clearFrames(id)
        try {
            activeDisplay.resize(replacement.width, replacement.height, resources.displayMetrics.densityDpi)
            activeDisplay.surface = replacement.surface
            reader = replacement
            previous?.close()
        } catch (failure: RuntimeException) {
            replacement.close()
            throw failure
        }
    }

    private fun sample(id: Long) {
        if (closing || ScreenConversationShare.state.value.sessionId != id) return
        captureOrEnd(id) {
            // Drain the latest buffer even while expanded, so the next PiP capture starts fresh.
            reader?.acquireLatestImage()?.use { image ->
                val now = SystemClock.elapsedRealtime()
                val generation = ScreenConversationShare.captureGeneration(id, now)
                if (generation != null) {
                    val jpeg = encodeImage(image)
                    if (jpeg.isNotEmpty()) ScreenConversationShare.publishFrame(id, generation, ChatLiveCameraFrame(jpeg, now))
                }
            }
            worker?.postDelayed({ sample(id) }, SAMPLE_INTERVAL_MS)
        }
    }

    private fun encodeImage(image: Image): ByteArray {
        val plane = image.planes.single()
        check(plane.pixelStride == 4)
        val paddedWidth = plane.rowStride / plane.pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        try {
            // Some producers omit the padding after the final row.
            val pixels = plane.buffer
            val requiredBytes = padded.rowBytes * padded.height
            val buffer = if (pixels.remaining() < requiredBytes) {
                java.nio.ByteBuffer.allocateDirect(requiredBytes).apply {
                    put(pixels)
                    rewind()
                }
            } else pixels
            padded.copyPixelsFromBuffer(buffer)
            val bitmap = if (paddedWidth == image.width) padded else Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
            try {
                return ByteArrayOutputStream().use { output ->
                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)) output.toByteArray() else byteArrayOf()
                }
            } finally {
                if (bitmap !== padded) bitmap.recycle()
            }
        } finally {
            padded.recycle()
        }
    }

    private inline fun captureOrEnd(id: Long, block: () -> Unit) {
        try {
            block()
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not acquire the screen image", failure)
            main.post {
                if (sessionId == id && !closing) endSession("画面の取得が中断されました。")
            }
        }
    }

    private fun endSession(error: String? = null) {
        if (closing) return
        closing = true
        sessionId?.let { ScreenConversationShare.finish(it, error) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        closing = true
        sessionId?.let { ScreenConversationShare.finish(it) }
        if (receiverRegistered) unregisterReceiver(screenOff)
        val activeProjection = projection
        projection = null
        activeProjection?.unregisterCallback(projectionCallback)
        val handler = worker
        worker = null
        if (handler == null) activeProjection?.stop()
        else {
            handler.removeCallbacksAndMessages(null)
            handler.post {
                display?.release()
                display = null
                reader?.close()
                reader = null
                activeProjection?.stop()
            }
            workerThread?.quitSafely()
        }
        workerThread = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LamiScreenConversation"
        private const val CHANNEL = "screen_conversation"
        private const val NOTIFICATION_ID = 81573
        private const val ACTION_START = "io.github.ninbyo02.lami.screen_conversation.START"
        private const val ACTION_STOP = "io.github.ninbyo02.lami.screen_conversation.STOP"
        private const val EXTRA_SESSION = "session"
        private const val EXTRA_CONSENT = "projection_consent"
        private const val MAX_EDGE = 1_440
        private const val SAMPLE_INTERVAL_MS = 500L

        fun startIntent(context: Context, id: Long, consent: Intent) =
            Intent(context, ScreenConversationService::class.java)
                .setAction(ACTION_START).putExtra(EXTRA_SESSION, id).putExtra(EXTRA_CONSENT, consent)

        fun stopAction(context: Context, id: Long): PendingIntent =
            PendingIntent.getService(
                context, id.hashCode(),
                Intent(context, ScreenConversationService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_SESSION, id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
    }
}
