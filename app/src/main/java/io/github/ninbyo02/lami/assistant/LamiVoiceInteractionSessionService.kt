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
    private class Invocation(val wakeTicket: String?, val screenRequested: Boolean, var awaitingFlags: Int) {
        var text: String? = null
        var screenshot: Bitmap? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private var pending: Invocation? = null
    private val screenTimeout = Runnable {
        pending?.let(::launch)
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
        val disabledContext = getUserDisabledShowContext() or getDisabledShowContext()
        val awaitingFlags = if (screenRequested && !overlapping)
            showFlags and ASSISTANT_SCREEN_SHOW_FLAGS and disabledContext.inv() else 0
        val invocation = Invocation(ticket, screenRequested, awaitingFlags)
        if (awaitingFlags != 0) {
            // Android requests the foreground context before showing the session.
            // Accept text and pixels independently before chat replaces that foreground app.
            pending = invocation
            handler.postDelayed(screenTimeout, SCREEN_TIMEOUT_MS)
        } else {
            launch(invocation)
        }
    }

    override fun onHandleAssist(state: AssistState) {
        super.onHandleAssist(state)
        val invocation = pending ?: return
        if (!state.isFocused || invocation.awaitingFlags and SHOW_WITH_ASSIST == 0) return
        try {
            invocation.text = assistStructureText(state.assistStructure)
        } catch (failure: RuntimeException) {
            Log.w("LamiAssistantScreen", "assist_text_unavailable", failure)
        }
        received(invocation, SHOW_WITH_ASSIST)
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        val invocation = pending ?: return
        if (invocation.awaitingFlags and SHOW_WITH_SCREENSHOT == 0) return
        invocation.screenshot = screenshot
        received(invocation, SHOW_WITH_SCREENSHOT)
    }

    private fun received(invocation: Invocation, flag: Int) {
        invocation.awaitingFlags = invocation.awaitingFlags and flag.inv()
        if (invocation.awaitingFlags == 0) launch(invocation)
    }

    private fun launch(invocation: Invocation) {
        pending = null
        handler.removeCallbacks(screenTimeout)
        val screenTicket = if (invocation.screenRequested && assistantScreenCaptureAllowed(context)) {
            Log.i("LamiAssistantScreen", "capture_available=${invocation.screenshot != null} text_available=${invocation.text != null}")
            AssistantScreenHandoff.issue(invocation.screenshot, invocation.text)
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
