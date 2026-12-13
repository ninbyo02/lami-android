package io.github.ninbyo02.lami.laya

/** Binder and worker threads share cancellation, without retaining request text. */
internal class LayaPendingRequests(private val capacity: Int = 16) {
    init { require(capacity > 0) }
    internal class Ticket(val deadlineMs: Long) {
        @Volatile private var cancelled = false
        fun isCurrent(nowMs: Long): Boolean = !cancelled && nowMs < deadlineMs
        fun cancel() { cancelled = true }
    }
    private val pending = mutableMapOf<Long, Ticket>()
    private var closed = false

    @Synchronized fun admit(id: Long, deadlineMs: Long): Ticket? {
        if (closed || id <= 0 || pending.size >= capacity || id in pending) return null
        return Ticket(deadlineMs).also { pending[id] = it }
    }

    @Synchronized fun cancel(id: Long) { pending[id]?.cancel() }
    @Synchronized fun finish(id: Long, ticket: Ticket) { if (pending[id] === ticket) pending.remove(id) }
    @Synchronized fun close() {
        closed = true
        pending.values.forEach(Ticket::cancel)
        pending.clear()
    }
}
