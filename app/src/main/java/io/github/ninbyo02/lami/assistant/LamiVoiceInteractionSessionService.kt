package io.github.ninbyo02.lami.assistant

import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

class LamiVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = LamiVoiceInteractionSession(this)
}

/** Reuse the existing chat Activity and composer instead of creating a second assistant UI. */
private class LamiVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    override fun onPrepareShow(args: Bundle?, showFlags: Int) {
        setUiEnabled(false)
        super.onPrepareShow(args, showFlags)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val ticket = args?.getString(EXTRA_ASSISTANT_WAKE_INVOCATION)
        try {
            if (ticket == null) AssistantLauncher.launchAssist(context)
            else AssistantLauncher.launchWakeWord(context, ticket)
        } catch (failure: RuntimeException) {
            ticket?.let(WakeWordStandby::discard)
            android.util.Log.w("LamiWakeWord", "assistant_session_launch_failed", failure)
        } finally {
            hide()
        }
    }
}
