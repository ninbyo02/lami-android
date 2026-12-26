package io.github.ninbyo02.lami.laya

import kotlinx.coroutines.CancellationException

/** Worker-confined resource cache. Every use still encodes and infers the current request. */
internal class LayaRuntimeCache<K, T : AutoCloseable>(
    private val nowMs: () -> Long,
    private val idleMs: Long,
) {
    init { require(idleMs > 0) }
    private var key: K? = null
    private var resource: T? = null
    private var expiresAt = 0L

    fun <R> use(
        key: K,
        retain: Boolean,
        isCurrent: () -> Boolean,
        open: () -> T,
        hold: Boolean = false,
        block: (T, Boolean) -> R,
    ): R {
        fun checkCurrent() { if (!isCurrent()) throw CancellationException("Laya request ended") }
        checkCurrent()
        if (!retain || this.key != key || nowMs() >= expiresAt) invalidate()
        val hit = resource != null
        val active = resource ?: open().also {
            this.key = key
            resource = it
        }
        return try {
            checkCurrent()
            block(active, hit).also { checkCurrent() }
        } catch (failure: Throwable) {
            invalidate()
            throw failure
        } finally {
            if (retain && isCurrent() && resource === active) {
                expiresAt = if (hold) Long.MAX_VALUE else nowMs() + idleMs
            } else invalidate()
        }
    }

    /** Returns the time to the next expiry, or null when no resource is retained. */
    fun expire(): Long? {
        if (resource == null || expiresAt == Long.MAX_VALUE) return null
        val remaining = expiresAt - nowMs()
        if (remaining <= 0) { invalidate(); return null }
        return remaining
    }

    fun invalidate() {
        val old = resource
        resource = null
        key = null
        expiresAt = 0
        old?.close()
    }
}
