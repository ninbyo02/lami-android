package io.github.ninbyo02.lami

import android.content.ComponentCallbacks2
import android.content.Context
import android.os.SystemClock
import androidx.annotation.MainThread
import io.github.ninbyo02.lami.ui.screens.home.LocalInferenceEngineHolder
import io.github.ninbyo02.lami.ui.screens.home.NpuConversationLifecycle
import io.github.ninbyo02.lami.ui.screens.home.NpuKotlinConversationProductRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class HeldEngineLifecycleBridge(
    private val holder: LocalInferenceEngineHolder,
    private val processScope: CoroutineScope,
    private val npuLifecycle: NpuConversationLifecycle = NpuKotlinConversationProductRoute,
) {
    private val startedOwners = mutableSetOf<Any>()
    private var pendingBackgroundJob: Job? = null
    private val npuVisibilityMutex = Mutex()

    @MainThread
    fun onStart(owner: Any) {
        if (!startedOwners.add(owner) || startedOwners.size != 1) return
        pendingBackgroundJob?.cancel()
        pendingBackgroundJob = null
        val nowElapsedMs = SystemClock.elapsedRealtime()
        processScope.launch { holder.notifyAppForegrounded(nowElapsedMs = nowElapsedMs) }
        processScope.launch {
            npuVisibilityMutex.withLock { npuLifecycle.notifyAppForegrounded(nowElapsedMs = nowElapsedMs) }
        }
    }

    @MainThread
    fun onStop(owner: Any) {
        if (!startedOwners.remove(owner) || startedOwners.isNotEmpty()) return
        val nowElapsedMs = SystemClock.elapsedRealtime()
        processScope.launch {
            npuVisibilityMutex.withLock { npuLifecycle.notifyAppBackgrounded(nowElapsedMs = nowElapsedMs) }
        }
        pendingBackgroundJob = processScope.launch {
            delay(GPU_HELD_ENGINE_ONSTOP_GRACE_MS)
            holder.notifyAppBackgrounded(nowElapsedMs = SystemClock.elapsedRealtime())
            pendingBackgroundJob = null
        }
    }

    fun onTrimMemory(scope: CoroutineScope, level: Int) {
        if (!isCriticalTrimLevel(level)) return
        notifyLowMemory(scope)
    }

    fun onLowMemory(scope: CoroutineScope) {
        notifyLowMemory(scope)
    }

    private fun notifyLowMemory(scope: CoroutineScope) {
        scope.launch { holder.notifyLifecycleEvent(reason = LOW_MEMORY_REASON) }
        scope.launch { npuLifecycle.notifyLowMemory() }
    }

    @Suppress("DEPRECATION")
    private fun isCriticalTrimLevel(level: Int): Boolean {
        return level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE
    }

    companion object {
        private const val LOW_MEMORY_REASON = "low-memory"
        private const val GPU_HELD_ENGINE_ONSTOP_GRACE_MS = 3_000L
        private var instance: HeldEngineLifecycleBridge? = null

        @MainThread
        fun getInstance(appContext: Context): HeldEngineLifecycleBridge = instance
            ?: HeldEngineLifecycleBridge(
                holder = LocalInferenceEngineHolder.getInstance(appContext),
                // The notification and the holder both need to outlive the stopping Activity.
                processScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            ).also { instance = it }
    }
}
