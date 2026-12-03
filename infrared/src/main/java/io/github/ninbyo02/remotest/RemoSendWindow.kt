package io.github.ninbyo02.remotest

import java.util.concurrent.TimeUnit

/** A conservative output window, not a receipt or an IR-output measurement. */
internal class RemoSendWindow(
    private val nanoTime: () -> Long = System::nanoTime,
    private val pause: (Long) -> Unit = { TimeUnit.NANOSECONDS.sleep(it) },
) {
    fun await(signal: RemoSignal, additionalQuietUs: Int = 0) {
        // Include quiet time kept outside the serialized waveform, with the same overall cap.
        val durationUs = (signal.data.sumOf { it.toLong() } + additionalQuietUs.toLong()).coerceAtMost(2_000_000L)
        val windowNs = durationUs * 1_000L + 100_000_000L
        val started = nanoTime()
        var interrupted = false
        try {
            while (true) {
                val remaining = windowNs - (nanoTime() - started)
                if (remaining <= 0) break
                try { pause(remaining) }
                catch (_: InterruptedException) { interrupted = true }
            }
        } finally {
            // The POST may already have emitted. Finishing the bounded window must not turn an
            // accepted response into a new request, or leave the next operation unprotected.
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
