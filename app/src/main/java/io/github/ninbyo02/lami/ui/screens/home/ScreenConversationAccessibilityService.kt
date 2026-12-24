package io.github.ninbyo02.lami.ui.screens.home

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityWindowInfo
import io.github.ninbyo02.lami.assistant.accessibilityWindowText
import io.github.ninbyo02.lami.assistant.assistantScreenCaptureAllowed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun screenConversationTextAccessEnabled(context: Context): Boolean =
    context.getSystemService(AccessibilityManager::class.java)
        ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        ?.any { info ->
            val service = info.resolveInfo.serviceInfo
            service.packageName == context.packageName && service.name == ScreenConversationAccessibilityService::class.java.name
        } == true

/** The extra Android permission is used only inside an authorized live projection. */
class ScreenConversationAccessibilityService : AccessibilityService() {
    private data class ActiveShare(val id: Long, val color: Int)
    private data class Target(val bounds: Rect, val text: String?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private var observation: Job? = null
    private var border: ScreenConversationBorder? = null

    private fun activeShare(state: ScreenConversationShareState): ActiveShare? = state.sessionId
        ?.takeIf { state.textAccessRequested && state.projectionReady && state.inPip && state.frameReady }
        ?.let { ActiveShare(it, state.borderColor) }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val previous = observation
        border?.hide()
        val indicator = ScreenConversationBorder(this)
        border = indicator
        observation = scope.launch {
            previous?.cancelAndJoin()
            ScreenConversationShare.state.map(::activeShare).distinctUntilChanged().collectLatest { share ->
                setWatching(share != null)
                if (share != null) observe(share, indicator)
            }
        }
    }

    private fun setWatching(watching: Boolean) {
        val info = serviceInfo ?: return
        val events = if (watching) WATCH_EVENTS else 0
        if (info.eventTypes != events) {
            info.eventTypes = events
            serviceInfo = info
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (activeShare(ScreenConversationShare.state.value) != null && event.packageName?.toString() != packageName) {
            changes.trySend(Unit)
        }
    }

    override fun onInterrupt() = Unit

    private suspend fun observe(share: ActiveShare, indicator: ScreenConversationBorder) {
        try {
            while (currentCoroutineContext().isActive) {
                val now = SystemClock.elapsedRealtime()
                val generation = ScreenConversationShare.captureGeneration(share.id, now)
                if (generation != null && assistantScreenCaptureAllowed(this)) {
                    val target = withContext(Dispatchers.Default) {
                        try {
                            readTarget()
                        } catch (failure: RuntimeException) {
                            Log.w(TAG, "screen_text_unavailable", failure)
                            null
                        }
                    }
                    val capturedAt = SystemClock.elapsedRealtime()
                    if (assistantScreenCaptureAllowed(this) &&
                        ScreenConversationShare.publishText(share.id, generation, capturedAt, target?.text)
                    ) {
                        if (target == null) indicator.hide() else indicator.show(target.bounds, share.color)
                    } else {
                        indicator.hide()
                    }
                } else {
                    ScreenConversationShare.clearText(share.id)
                    indicator.hide()
                }
                // Change events refresh the lightweight tree promptly. The slow fallback also
                // handles windows that do not report every scroll/content change.
                withTimeoutOrNull(1_000L) { changes.receive() }
                delay(200L)
            }
        } finally {
            ScreenConversationShare.clearText(share.id)
            indicator.hide()
        }
    }

    private fun readTarget(): Target? {
        val candidates = windows.filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.displayId == Display.DEFAULT_DISPLAY &&
                !it.isInPictureInPictureMode
        }.sortedWith(compareByDescending<AccessibilityWindowInfo> { it.isActive || it.isFocused }.thenByDescending { it.layer })
        for (window in candidates) {
            val root = window.root
            if (root?.packageName?.toString() == packageName) continue
            val bounds = Rect().also(window::getBoundsInScreen)
            if (bounds.isEmpty) continue
            return Target(bounds, root?.let { accessibilityWindowText(it, bounds) })
        }
        return null
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        observation?.cancel()
        observation = null
        ScreenConversationShare.state.value.sessionId?.let(ScreenConversationShare::clearText)
        border?.hide()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        observation?.cancel()
        scope.cancel()
        changes.close()
        ScreenConversationShare.state.value.sessionId?.let(ScreenConversationShare::clearText)
        border?.hide()
        border = null
        super.onDestroy()
    }

    private companion object {
        const val TAG = "LamiScreenAccess"
        const val WATCH_EVENTS = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED or AccessibilityEvent.TYPE_VIEW_SCROLLED or AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
    }
}

/** This trusted accessibility overlay is transparent and never handles input. */
private class ScreenConversationBorder(context: Context) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private val view = BorderView(context)
    private var bounds: Rect? = null

    @Suppress("RtlHardcoded") // Accessibility bounds use absolute screen coordinates.
    fun show(target: Rect, color: Int) {
        if (bounds == target && view.color == color) return
        view.color = color
        val layout = WindowManager.LayoutParams(
            target.width(), target.height(), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = target.left
            y = target.top
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            title = "LAMI screen reference"
        }
        try {
            if (bounds == null) manager.addView(view, layout) else manager.updateViewLayout(view, layout)
            bounds = Rect(target)
            view.invalidate()
        } catch (failure: RuntimeException) {
            Log.w("LamiScreenAccess", "screen_border_unavailable", failure)
            hide()
        }
    }

    fun hide() {
        if (bounds == null && view.parent == null) return
        bounds = null
        try {
            manager.removeViewImmediate(view)
        } catch (failure: RuntimeException) {
            Log.w("LamiScreenAccess", "screen_border_removal_failed", failure)
        }
    }

    private class BorderView(context: Context) : View(context) {
        var color: Int = 0
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * resources.displayMetrics.density
        }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onDraw(canvas: Canvas) {
            paint.color = color
            val inset = paint.strokeWidth / 2f
            canvas.drawRect(inset, inset, width - inset, height - inset, paint)
        }
    }
}
