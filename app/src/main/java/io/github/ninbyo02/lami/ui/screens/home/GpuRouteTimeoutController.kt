package io.github.ninbyo02.lami.ui.screens.home

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class GpuRouteCompletionOwner {
    RUN_RESULT,
    OPERATION_TIMEOUT,
    WATCHDOG_TIMEOUT;

    val timedOut: Boolean get() = this != RUN_RESULT
}

/** Arbitrates the experimental GPU timeouts for one already-persisted assistant row. */
internal class GpuRouteTimeoutController(
    private val messageId: Int,
    private val persistenceMutex: Mutex,
) {
    private val owner = AtomicReference<GpuRouteCompletionOwner?>(null)
    private var timeoutPersisted = false // Guarded by persistenceMutex.

    val rejectsCallbacks: Boolean get() = owner.get()?.timedOut == true
    val watchdogOwnsTimeout: Boolean get() = owner.get() == GpuRouteCompletionOwner.WATCHDOG_TIMEOUT

    fun claimOperationTimeout(): Boolean =
        owner.compareAndSet(null, GpuRouteCompletionOwner.OPERATION_TIMEOUT)

    fun claimWatchdogTimeout(): Boolean =
        owner.compareAndSet(null, GpuRouteCompletionOwner.WATCHDOG_TIMEOUT)

    fun claimRunResult(): GpuRouteCompletionOwner {
        owner.compareAndSet(null, GpuRouteCompletionOwner.RUN_RESULT)
        return requireNotNull(owner.get())
    }

    suspend fun persistTimeout(
        timeoutOwner: GpuRouteCompletionOwner,
        isCurrent: () -> Boolean,
        persistFailure: suspend (Int) -> Unit,
    ): Boolean = persistenceMutex.withLock {
        if (!timeoutOwner.timedOut || owner.get() != timeoutOwner || timeoutPersisted || !isCurrent()) {
            return@withLock false
        }
        currentCoroutineContext().ensureActive()
        // Stop uses the same mutex. Once the timeout owns the write, finish the
        // short terminal update even if its coroutine is cancelled by Stop.
        withContext(NonCancellable) {
            persistFailure(messageId)
            timeoutPersisted = true
        }
        true
    }
}
