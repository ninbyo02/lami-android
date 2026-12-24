package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class ScreenConversationShareState(
    val sessionId: Long? = null,
    val projectionReady: Boolean = false,
    val enteringPip: Boolean = false,
    val inPip: Boolean = false,
    val frameReady: Boolean = false,
    val textReady: Boolean = false,
    val textAccessRequested: Boolean = false,
    val borderColor: Int = 0,
    val error: String? = null,
)

/** Process-local ownership and frame handoff between the foreground service and live conversation. */
internal object ScreenConversationShare {
    private val mutableState = MutableStateFlow(ScreenConversationShareState())
    val state = mutableState.asStateFlow()
    private val frames = ScreenConversationFrames()
    private val texts = ScreenConversationTexts()
    private var generation = 0L
    private var captureAfter = Long.MAX_VALUE
    private var capturedContentVisible = true

    @Synchronized
    fun start(context: Context, consent: Intent, borderColor: Int, textAccessRequested: Boolean): Long? {
        if (mutableState.value.sessionId != null) return null
        val id = SystemClock.elapsedRealtimeNanos()
        invalidateFrames()
        capturedContentVisible = true
        mutableState.value = ScreenConversationShareState(
            sessionId = id, borderColor = borderColor, textAccessRequested = textAccessRequested,
        )
        return try {
            ContextCompat.startForegroundService(context, ScreenConversationService.startIntent(context, id, consent))
            id
        } catch (failure: RuntimeException) {
            Log.w("LamiScreenConversation", "Could not start the foreground service", failure)
            finish(id, "画面共有サービスを開始できませんでした。")
            null
        }
    }

    @Synchronized
    fun markReady(id: Long) {
        val current = mutableState.value
        if (current.sessionId == id) mutableState.value = current.copy(projectionReady = true)
    }

    @Synchronized
    fun beginPip(id: Long): Boolean {
        val current = mutableState.value
        if (current.sessionId != id || !current.projectionReady || current.inPip || current.enteringPip) return false
        mutableState.value = current.copy(enteringPip = true)
        return true
    }

    @Synchronized
    fun pipChanged(id: Long, inPip: Boolean) {
        val current = mutableState.value
        if (current.sessionId != id) return
        invalidateFrames()
        captureAfter = if (inPip) SystemClock.elapsedRealtime() + PIP_SETTLE_MS else Long.MAX_VALUE
        mutableState.value = current.copy(inPip = inPip, enteringPip = false, frameReady = false, textReady = false)
    }

    @Synchronized
    fun setContentVisible(id: Long, visible: Boolean) {
        val current = mutableState.value
        if (current.sessionId != id || capturedContentVisible == visible) return
        capturedContentVisible = visible
        invalidateFrames()
        mutableState.value = current.copy(frameReady = false, textReady = false)
    }

    @Synchronized
    fun clearFrames(id: Long) {
        val current = mutableState.value
        if (current.sessionId != id) return
        invalidateFrames()
        mutableState.value = current.copy(frameReady = false, textReady = false)
    }

    @Synchronized
    fun captureGeneration(id: Long, now: Long): Long? {
        val current = mutableState.value
        return generation.takeIf {
            current.sessionId == id && current.projectionReady && current.inPip &&
                capturedContentVisible && now >= captureAfter
        }
    }

    @Synchronized
    fun publishFrame(id: Long, capturedGeneration: Long, frame: ChatLiveCameraFrame) {
        if (capturedGeneration != captureGeneration(id, frame.elapsedRealtimeMs)) return
        frames.offer(frame)
        val current = mutableState.value
        if (!current.frameReady) mutableState.value = current.copy(frameReady = true)
    }

    @Synchronized
    fun publishText(id: Long, capturedGeneration: Long, capturedAt: Long, text: String?): Boolean {
        if (!mutableState.value.textAccessRequested || capturedGeneration != captureGeneration(id, capturedAt)) return false
        texts.offer(capturedAt, text)
        val current = mutableState.value
        val ready = text != null
        if (current.textReady != ready) mutableState.value = current.copy(textReady = ready)
        return true
    }

    @Synchronized
    fun clearText(id: Long) {
        val current = mutableState.value
        if (current.sessionId != id) return
        texts.clear()
        if (current.textReady) mutableState.value = current.copy(textReady = false)
    }

    @Synchronized
    fun textAt(id: Long, time: Long): String? =
        if (mutableState.value.sessionId == id && mutableState.value.inPip && capturedContentVisible) {
            texts.at(time)
        } else null

    @Synchronized
    fun framesAt(id: Long, start: Long, end: Long, maxFrames: Int): List<ChatLiveCameraFrame> =
        if (mutableState.value.sessionId == id && mutableState.value.inPip && capturedContentVisible) {
            frames.snapshot(start, end, maxFrames)
        } else emptyList()

    fun isContinuingInPip(id: Long?): Boolean {
        val current = mutableState.value
        return id != null && current.sessionId == id && (current.inPip || current.enteringPip)
    }

    fun isVoiceActive(id: Long?, lifecycleState: Lifecycle.State): Boolean {
        if (id == null) return lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
        val current = mutableState.value
        return current.sessionId == id && current.projectionReady && current.inPip &&
            lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    }

    /** Clear access immediately, independently of when Android destroys the service. */
    @Synchronized
    fun stop(context: Context, id: Long, error: String? = null) {
        if (finish(id, error)) context.stopService(Intent(context, ScreenConversationService::class.java))
    }

    @Synchronized
    fun finish(id: Long, error: String? = null): Boolean {
        if (mutableState.value.sessionId != id) return false
        invalidateFrames()
        captureAfter = Long.MAX_VALUE
        mutableState.value = ScreenConversationShareState(error = error)
        return true
    }

    private fun invalidateFrames() {
        generation++
        frames.clear()
        texts.clear()
    }

    private const val PIP_SETTLE_MS = 600L
}
