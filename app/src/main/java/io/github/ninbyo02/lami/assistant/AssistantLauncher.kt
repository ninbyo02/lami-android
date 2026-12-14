package io.github.ninbyo02.lami.assistant

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import io.github.ninbyo02.lami.MainActivity
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

internal object AssistantLauncher {
    private class PendingLaunch(val identifier: String, val autoSubmit: Boolean)

    // MainActivity is exported for the launcher. Only a matching, unused in-process
    // request can authorize voice input, and its mode lives in this process.
    private val pendingLaunch = AtomicReference<PendingLaunch?>()

    fun launchAssist(context: Context, autoSubmit: Boolean = true) {
        if (!isAssistantInputUnlocked(context)) return
        val request = PendingLaunch(UUID.randomUUID().toString(), autoSubmit)
        val intent = Intent(context, MainActivity::class.java).apply {
            identifier = request.identifier
            addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NEW_TASK
            )
        }
        pendingLaunch.set(request)
        try {
            context.startActivity(intent)
        } catch (failure: RuntimeException) {
            pendingLaunch.compareAndSet(request, null)
            throw failure
        }
    }

    fun consumeLaunch(context: Context, intent: Intent): Boolean? {
        val request = pendingLaunch.get() ?: return null
        if (intent.identifier != request.identifier || !pendingLaunch.compareAndSet(request, null)) return null

        intent.identifier = null
        return request.autoSubmit.takeIf { isAssistantInputUnlocked(context) }
    }
}

internal fun isAssistantInputUnlocked(context: Context): Boolean {
    val keyguard = context.getSystemService(KeyguardManager::class.java) ?: return false
    return !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
}
