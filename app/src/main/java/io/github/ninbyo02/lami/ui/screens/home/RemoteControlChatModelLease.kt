package io.github.ninbyo02.lami.ui.screens.home

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Also gates the ordinary composer until a cancelled native generation has finished cleanup. */
internal object RemoteControlChatModelLease {
    private val mutex = Mutex()
    private val running = MutableStateFlow(false)
    val busy = running.asStateFlow()
    private val normalDrain = RemoteControlNormalDrainRegistry()
    val normalDraining = normalDrain.draining
    fun trackNormal(job: Job?) = normalDrain.track(job)
    suspend fun awaitNormalDrain() = normalDrain.awaitDrain()
    private val conversationIds = AtomicInteger(-1)
    fun nextConversationId(): Int = conversationIds.getAndDecrement()
    suspend fun <T> run(block: suspend () -> T): T = mutex.withLock {
        running.value = true
        try { normalDrain.awaitDrain(); block() } finally { running.value = false }
    }

    /** External SDK maintenance only; never nest inside run/its prepare or finish callbacks. */
    internal suspend fun <T> runMaintenance(block: suspend () -> T): T = mutex.withLock { block() }

    /** Normal-job cleanup must skip rather than wait when run is draining that same job. */
    internal suspend fun tryRunMaintenance(block: suspend () -> Unit): Boolean {
        if (!mutex.tryLock()) return false
        try { block(); return true } finally { mutex.unlock() }
    }
}

/** Cancelled native work and its cleanup can outlive the ordinary chat's visible job reference. */
internal class RemoteControlNormalDrainRegistry {
    private val monitor = Any()
    private val jobs = linkedSetOf<Job>()
    private val pending = MutableStateFlow(false)
    val draining = pending.asStateFlow()

    fun track(job: Job?) {
        if (job == null) return
        val added = synchronized(monitor) {
            if (job.isCompleted || !jobs.add(job)) false
            else { pending.value = true; true }
        }
        if (added) job.invokeOnCompletion {
            synchronized(monitor) { jobs.remove(job); pending.value = jobs.isNotEmpty() }
        }
    }

    suspend fun awaitDrain() {
        while (true) {
            currentCoroutineContext().ensureActive()
            val snapshot = synchronized(monitor) { jobs.toList() }
            if (snapshot.isEmpty()) return
            snapshot.forEach { it.join() }
            // New cleanup jobs may have been registered while the previous snapshot drained.
        }
    }
}
