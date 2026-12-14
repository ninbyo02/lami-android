package io.github.ninbyo02.lami.sesame

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun Context.sesameActivity(): Activity? {
    var current: Context = this
    val visited = mutableSetOf<Context>()
    while (visited.add(current)) {
        if (current is Activity) return current
        current = (current as? ContextWrapper)?.baseContext ?: return null
    }
    return null
}

/** A fresh OS authentication is required for each exact pending unlock. Never voice-authenticate. */
internal suspend fun authenticateSesameUnlock(
    context: Context,
    pending: SesamePendingAction,
): Boolean = withContext(Dispatchers.Main.immediate) {
    if (pending.action != SesameAction.UNLOCK) return@withContext false
    val activity = context.sesameActivity() ?: return@withContext false
    val lifecycle = (activity as? LifecycleOwner)?.lifecycle ?: return@withContext false
    if (activity.isFinishing || activity.isDestroyed ||
        !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@withContext false
    val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
        BiometricManager.Authenticators.DEVICE_CREDENTIAL
    val manager = activity.getSystemService(BiometricManager::class.java)
    if (manager?.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
        return@withContext false
    }
    val authenticated = withTimeoutOrNull(60_000L) {
        suspendCancellableCoroutine<Boolean> { continuation ->
            val cancellation = CancellationSignal()
            continuation.invokeOnCancellation { cancellation.cancel() }
            try {
                val prompt = BiometricPrompt.Builder(activity)
                    .setTitle(pending.registration.name + "を解錠")
                    .setSubtitle("今回の解錠を本人確認で承認します")
                    .setDescription("認証後、この鍵に一度だけ解錠を要求します。")
                    .setAllowedAuthenticators(authenticators)
                    .setConfirmationRequired(true)
                    .build()
                prompt.authenticate(cancellation, activity.mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            if (continuation.isActive) continuation.resume(true)
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            if (continuation.isActive) continuation.resume(false)
                        }
                    })
            } catch (_: Exception) {
                cancellation.cancel()
                if (continuation.isActive) continuation.resume(false)
            }
        }
    } == true
    if (!authenticated) return@withContext false

    // A credential screen can temporarily pause the Activity. Resume before allowing the command;
    // Home/background, a destroyed Activity, or a cancelled coroutine must never unlock later.
    withTimeoutOrNull(2_000L) {
        while (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            if (activity.isFinishing || activity.isDestroyed ||
                lifecycle.currentState == Lifecycle.State.DESTROYED) return@withTimeoutOrNull false
            delay(50)
        }
        !activity.isFinishing && !activity.isDestroyed
    } == true
}
