package io.github.ninbyo02.lami.assistant

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordDetection
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

internal data class AuthorizedAssistantLaunch(
    val autoSubmit: Boolean,
    val wakeDetection: WakeWordDetection? = null,
    val screenTicket: String? = null,
)

internal object AssistantLauncher {
    private class PendingLaunch(val identifier: String, val launch: AuthorizedAssistantLaunch)

    // MainActivity is exported for the launcher. Only a matching, unused in-process
    // request can authorize voice input, and its mode lives in this process.
    private val pendingLaunch = AtomicReference<PendingLaunch?>()

    fun launchAssist(context: Context, autoSubmit: Boolean = true, screenTicket: String? = null) {
        launch(context, AuthorizedAssistantLaunch(autoSubmit, screenTicket = screenTicket))
    }

    /** A system voice session must present a live, single-use in-process detection ticket. */
    fun launchWakeWord(context: Context, ticket: String, screenTicket: String? = null) {
        val detection = WakeWordStandby.consume(ticket)
        if (detection == null) {
            screenTicket?.let(AssistantScreenHandoff::discard)
            return
        }
        launch(context, AuthorizedAssistantLaunch(autoSubmit = true, wakeDetection = detection, screenTicket = screenTicket))
    }

    private fun launch(context: Context, launch: AuthorizedAssistantLaunch) {
        if (!isAssistantInputUnlocked(context)) {
            launch.screenTicket?.let(AssistantScreenHandoff::discard)
            return
        }
        val request = PendingLaunch(UUID.randomUUID().toString(), launch)
        val intent = Intent(context, MainActivity::class.java).apply {
            identifier = request.identifier
            addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NEW_TASK
            )
        }
        pendingLaunch.getAndSet(request)?.launch?.screenTicket?.let(AssistantScreenHandoff::discard)
        try {
            context.startActivity(intent)
        } catch (failure: RuntimeException) {
            pendingLaunch.compareAndSet(request, null)
            launch.screenTicket?.let(AssistantScreenHandoff::discard)
            throw failure
        }
    }

    fun consumeLaunch(context: Context, intent: Intent): AuthorizedAssistantLaunch? {
        val request = pendingLaunch.get() ?: return null
        if (intent.identifier != request.identifier || !pendingLaunch.compareAndSet(request, null)) return null

        intent.identifier = null
        if (!isAssistantInputUnlocked(context)) {
            request.launch.screenTicket?.let(AssistantScreenHandoff::discard)
            return null
        }
        return request.launch
    }
}

internal fun isAssistantInputUnlocked(context: Context): Boolean {
    val keyguard = context.getSystemService(KeyguardManager::class.java) ?: return false
    return !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
}
