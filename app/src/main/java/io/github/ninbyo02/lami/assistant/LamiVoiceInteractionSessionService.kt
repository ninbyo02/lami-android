package io.github.ninbyo02.lami.assistant

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log

class LamiVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = LamiVoiceInteractionSession(this)
}

/** Reuse the existing chat Activity and composer instead of creating a second assistant UI. */
private class LamiVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    private class Invocation(val wakeTicket: String?, val screenRequested: Boolean)

    private val handler = Handler(Looper.getMainLooper())
    private var pending: Invocation? = null
    private val screenTimeout = Runnable {
        pending?.let { launch(it, null) }
    }

    override fun onPrepareShow(args: Bundle?, showFlags: Int) {
        setUiEnabled(false)
        super.onPrepareShow(args, showFlags)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val ticket = args?.getString(EXTRA_ASSISTANT_WAKE_INVOCATION)
        val overlapping = pending != null
        cancelPending()
        val screenRequested = assistantScreenCaptureAllowed(context) &&
            showFlags and ASSISTANT_SCREEN_SHOW_FLAGS != 0
        val invocation = Invocation(ticket, screenRequested)
        val disabledContext = getUserDisabledShowContext() or getDisabledShowContext()
        val canReceiveScreenshot = screenRequested && !overlapping &&
            showFlags and ASSISTANT_SCREEN_SHOW_FLAGS == ASSISTANT_SCREEN_SHOW_FLAGS &&
            disabledContext and ASSISTANT_SCREEN_SHOW_FLAGS == 0
        if (canReceiveScreenshot) {
            // Android requests the foreground screenshot before showing the session.
            // Wait for its callback before the chat Activity replaces that foreground app.
            pending = invocation
            handler.postDelayed(screenTimeout, SCREEN_TIMEOUT_MS)
        } else {
            launch(invocation, null)
        }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        val invocation = pending ?: return
        launch(invocation, screenshot)
    }

    private fun launch(invocation: Invocation, screenshot: Bitmap?) {
        pending = null
        handler.removeCallbacks(screenTimeout)
        val screenTicket = if (invocation.screenRequested && assistantScreenCaptureAllowed(context)) {
            Log.i("LamiAssistantScreen", "capture_available=${screenshot != null}")
            AssistantScreenHandoff.issue(screenshot)
        } else null
        try {
            if (invocation.wakeTicket == null) AssistantLauncher.launchAssist(context, screenTicket = screenTicket)
            else AssistantLauncher.launchWakeWord(context, invocation.wakeTicket, screenTicket)
        } catch (failure: RuntimeException) {
            invocation.wakeTicket?.let(WakeWordStandby::discard)
            screenTicket?.let(AssistantScreenHandoff::discard)
            Log.w("LamiWakeWord", "assistant_session_launch_failed", failure)
        } finally {
            hide()
        }
    }

    override fun onHide() {
        cancelPending()
        super.onHide()
    }

    override fun onDestroy() {
        cancelPending()
        super.onDestroy()
    }

    private fun cancelPending() {
        handler.removeCallbacks(screenTimeout)
        pending?.wakeTicket?.let(WakeWordStandby::discard)
        pending = null
    }

    private companion object {
        const val SCREEN_TIMEOUT_MS = 700L
    }
}
