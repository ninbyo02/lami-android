package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Serializes one explicitly held infrared command. Call [start] only after a real long press;
 * ordinary clicks remain the caller's single-send path. By default, the next frame is scheduled
 * 100 ms after the previous blocking transmission returns, matching the Panasonic lighting example:
 * https://developer.mamezou-tech.com/blogs/2025/03/28/ir-remote-control-with-attiny13a_epi2/
 * A caller may supply a separate repeat pattern and completion-to-next-pattern pause. Sony uses
 * a three-frame initial press followed by a single 45 ms period with no added pause. Its trailing
 * OFF interval already contains the protocol gap. Android transmission is synchronous; OS and
 * hardware scheduling can add latency, so this is not a guarantee of precise optical cadence.
 *
 * [stop] cancels unsent frames without interrupting a transmission already in progress. In that
 * case [isActive] becomes false immediately, but [isBusy] stays true until that frame finishes.
 * The caller must keep other send paths disabled until [onStopped] arrives. A stopped generation
 * cannot schedule another frame. Any transmission/scheduling error stops the hold, without retry.
 *
 * Every accepted start produces exactly one [onStopped] when it ends, including scheduling failure.
 * Callbacks may run on the caller or worker thread; marshal them to the UI thread when necessary.
 * [start] returns false only if this controller is closed or a previous session is still busy.
 * No signal is sent by construction, stop, or close. The controller makes a defensive signal copy.
 */
class InfraredHoldController internal constructor(
    private val transmit: (RemoSignal) -> Unit,
    private val onFailure: (Throwable) -> Unit,
    private val onStopped: () -> Unit,
    private val scheduler: InfraredHoldScheduler,
    private val repeatPauseMillis: Long,
) : AutoCloseable {
    constructor(
        transmit: (RemoSignal) -> Unit,
        onFailure: (Throwable) -> Unit,
        onStopped: () -> Unit = {},
    ) : this(transmit, onFailure, onStopped, ExecutorHoldScheduler(), 100L)

    init {
        require(repeatPauseMillis >= 0) { "A held frame cannot have a negative pause after transmission." }
    }

    private val lock = Any()
    private var closed = false
    private var current: Session? = null

    /** True only while this session is still permitted to send more held frames. */
    val isActive: Boolean get() = synchronized(lock) { current?.active == true }

    /** Includes an in-flight transmission that is draining after stop was requested. */
    val isBusy: Boolean get() = synchronized(lock) { current != null }

    fun start(
        signal: RemoSignal,
        repeatSignal: RemoSignal = signal,
        repeatPauseMillis: Long = this.repeatPauseMillis,
    ): Boolean {
        require(repeatPauseMillis >= 0) { "A held frame cannot have a negative pause after transmission." }
        var failure: Throwable? = null
        var stopped: Session? = null
        synchronized(lock) {
            if (closed || current != null) return false
            val session = Session(immutableSnapshot(signal), immutableSnapshot(repeatSignal), repeatPauseMillis)
            current = session
            try {
                session.pending = scheduler.schedule(0L) { sendFrame(session) }
            } catch (error: Throwable) {
                failure = error
                session.active = false
                stopped = finishLocked(session)
            }
        }
        notifyEnd(failure, stopped)
        return true
    }

    fun stop() {
        val stopped = synchronized(lock) { stopLocked() }
        notifyEnd(null, stopped)
    }

    override fun close() {
        val stopped = synchronized(lock) {
            if (closed) return
            closed = true
            stopLocked()
        }
        try {
            scheduler.close()
        } finally {
            notifyEnd(null, stopped)
        }
    }

    private fun sendFrame(session: Session) {
        val signal = synchronized(lock) {
            if (closed || current !== session || !session.active) null
            else {
                session.pending = null
                session.inFlight = true
                if (session.sentInitial) session.repeatSignal else session.initialSignal.also {
                    session.sentInitial = true
                }
            }
        }
        if (signal == null) return

        var failure: Throwable? = try {
            transmit(signal)
            null
        } catch (error: Throwable) {
            error
        }
        var stopped: Session? = null
        synchronized(lock) {
            session.inFlight = false
            if (current === session) {
                if (failure != null || closed || !session.active) {
                    session.active = false
                    stopped = finishLocked(session)
                } else {
                    try {
                        session.pending = scheduler.schedule(session.repeatPauseMillis) { sendFrame(session) }
                    } catch (error: Throwable) {
                        failure = error
                        session.active = false
                        stopped = finishLocked(session)
                    }
                }
            }
        }
        notifyEnd(failure, stopped)
    }

    /** Caller owns lock; an in-flight frame retains the session until its completion. */
    private fun stopLocked(): Session? {
        val session = current ?: return null
        session.active = false
        session.pending?.cancel()
        session.pending = null
        return if (session.inFlight) null else finishLocked(session)
    }

    private fun finishLocked(session: Session): Session? {
        if (current !== session || session.notified) return null
        current = null
        session.notified = true
        return session
    }

    private fun notifyEnd(failure: Throwable?, stopped: Session?) {
        try {
            failure?.let(onFailure)
        } finally {
            if (stopped != null) onStopped()
        }
    }

    private fun immutableSnapshot(signal: RemoSignal): RemoSignal =
        signal.copy(data = Collections.unmodifiableList(ArrayList(signal.data)))

    private class Session(
        val initialSignal: RemoSignal,
        val repeatSignal: RemoSignal,
        val repeatPauseMillis: Long,
    ) {
        var sentInitial = false
        var active = true
        var inFlight = false
        var notified = false
        var pending: InfraredHoldTask? = null
    }
}

/** Injectable queue used by deterministic JVM tests; the production queue has one worker. */
internal interface InfraredHoldScheduler : AutoCloseable {
    fun schedule(delayMillis: Long, task: () -> Unit): InfraredHoldTask
}

internal fun interface InfraredHoldTask {
    fun cancel()
}

private class ExecutorHoldScheduler : InfraredHoldScheduler {
    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "LamiInfraredHold").apply { isDaemon = true }
    }

    override fun schedule(delayMillis: Long, task: () -> Unit): InfraredHoldTask {
        val future = executor.schedule(task, delayMillis, TimeUnit.MILLISECONDS)
        return InfraredHoldTask { future.cancel(false) }
    }

    override fun close() {
        // Do not interrupt a hardware transmit already in progress. Its completion cannot repeat.
        executor.shutdown()
    }
}
