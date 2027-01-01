package io.github.ninbyo02.lami.viewmodels

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

/** Orders request changes, HTTP call ownership, and publication of request state. */
internal class RemoteRequestOwner {
    private class Request(val generation: Long, val job: Job?) {
        var cancelCall: (() -> Unit)? = null

        fun cancel(replacementJob: Job? = null) {
            try {
                if (job !== replacementJob) job?.cancel()
            } finally {
                cancelCall?.invoke()
            }
        }
    }

    private val lock = Any()
    private var generation = 0L
    private var request: Request? = null

    val currentGeneration: Long get() = synchronized(lock) { generation }

    fun begin(job: Job?, publish: () -> Unit): Long {
        val previous: Request?
        val startedGeneration: Long
        synchronized(lock) {
            job?.ensureActive()
            previous = request
            startedGeneration = ++generation
            request = Request(startedGeneration, job)
            publish()
        }
        // A call or job cancellation may run callbacks. Cancel only the detached request.
        previous?.cancel(replacementJob = job)
        return startedGeneration
    }

    fun cancel(publish: () -> Unit) {
        val cancelled = synchronized(lock) {
            generation++
            val previous = request
            request = null
            publish()
            previous
        }
        cancelled?.cancel()
    }

    fun finish(generation: Long, publish: () -> Unit): Boolean = synchronized(lock) {
        if (request?.generation != generation) return@synchronized false
        request = null
        publish()
        true
    }

    fun hasActiveRequest(): Boolean = synchronized(lock) {
        request?.let { it.job?.isActive != false } == true
    }

    fun isActive(generation: Long): Boolean = synchronized(lock) { activeRequest(generation) != null }

    fun ensureActive(generation: Long) {
        if (!isActive(generation)) throw CancellationException("remote request stopped")
    }

    fun publishIfActive(generation: Long, publish: () -> Unit): Boolean = synchronized(lock) {
        if (activeRequest(generation) == null) return@synchronized false
        publish()
        true
    }

    fun isIdleAt(generation: Long): Boolean = synchronized(lock) {
        this.generation == generation && request == null
    }

    fun publishIfIdle(generation: Long, publish: () -> Boolean): Boolean = synchronized(lock) {
        this.generation == generation && request == null && publish()
    }

    fun registerCall(generation: Long, cancelCall: () -> Unit) {
        val registered = synchronized(lock) {
            val owner = activeRequest(generation) ?: return@synchronized false
            check(owner.cancelCall == null) { "remote request already owns an HTTP call" }
            owner.cancelCall = cancelCall
            true
        }
        if (!registered) {
            cancelCall()
            throw CancellationException("remote request stopped")
        }
    }

    fun releaseCall(generation: Long, cancelCall: () -> Unit) {
        synchronized(lock) {
            val owner = request ?: return
            if (owner.generation == generation && owner.cancelCall === cancelCall) owner.cancelCall = null
        }
    }

    fun cancelCall(generation: Long) {
        val cancelCall = synchronized(lock) { request?.takeIf { it.generation == generation }?.cancelCall }
        cancelCall?.invoke()
    }

    private fun activeRequest(generation: Long): Request? =
        request?.takeIf { it.generation == generation && it.job?.isActive != false }
}
