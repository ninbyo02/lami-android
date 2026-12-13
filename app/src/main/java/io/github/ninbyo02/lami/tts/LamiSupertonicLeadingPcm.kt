package io.github.ninbyo02.lami.tts

/** Stream past a long quiet startup while preserving an 80 ms guard before the first signal.
 * The 10 ms RMS boundary matches ChatReplyPcm. Brief closures and immediate weak onsets pass intact. */
internal class LamiSupertonicLeadingPcm {
    private var pending = FloatArray(0)
    private var size = 0
    private var scanned = 0
    private var released = false
    var trimmedFrames: Int = 0
        private set

    fun append(samples: FloatArray): FloatArray? {
        if (released) return samples
        if (pending.size < size + samples.size) pending = pending.copyOf(maxOf(size + samples.size, pending.size * 2, 12_000))
        samples.copyInto(pending, size); size += samples.size
        while (scanned + WINDOW <= size) {
            var energy = 0.0
            for (index in scanned until scanned + WINDOW) energy += pending[index].toDouble() * pending[index]
            if (energy >= QUIET_POWER * WINDOW) {
                val trim = if (scanned >= MINIMUM_QUIET) scanned - GUARD else 0
                return release(trim)
            }
            scanned += WINDOW
        }
        // An uncertain/silent prefix must not stall the stream or grow without a bound.
        return if (size >= MAXIMUM_PENDING) release(0) else null
    }

    fun finish(): FloatArray? = if (released || size == 0) null else release(0)

    private fun release(trim: Int): FloatArray {
        trimmedFrames = trim
        return pending.copyOfRange(trim, size).also { released = true; pending = FloatArray(0) }
    }

    private companion object {
        const val WINDOW = 240 // 10 ms at the app's 24 kHz PCM contract.
        const val QUIET_POWER = 0.00001
        const val MINIMUM_QUIET = 24_000 / 5 // Only shorten a clearly sustained >=200 ms startup.
        const val GUARD = 24_000 * 80 / 1_000
        const val MAXIMUM_PENDING = 24_000
    }
}
