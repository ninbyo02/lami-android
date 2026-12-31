package io.github.ninbyo02.lami.tts

import kotlin.math.abs
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.selects.select

internal class ChatReplyAudioPresentation(
    /** A negative value asks the player to locate the first audible streaming samples. */
    val playedFrames: Long,
    val onPresented: () -> Unit,
) : AbstractCoroutineContextElement(Key) {
    /** A short CPU opening needs a small head start for the longer following clause. */
    @Volatile var startupReserveMillis: Long = 0L
    /** Cached short openings can precede the next text by the time synthesis used to take. */
    @Volatile var startupTextLeadMillis: Long = 0L
    val followingPhraseStarted = CompletableDeferred<Unit>()
    val followingPhraseReady = CompletableDeferred<Unit>()

    suspend fun awaitStartupReserve() {
        if (startupReserveMillis <= 0L || followingPhraseReady.isCompleted) return
        if (startupTextLeadMillis > 0L) withTimeoutOrNull(startupTextLeadMillis) {
            select {
                followingPhraseStarted.onAwait { }
                followingPhraseReady.onAwait { }
            }
        }
        if (!followingPhraseReady.isCompleted) withTimeoutOrNull(startupReserveMillis) { followingPhraseReady.await() }
    }
    companion object Key : CoroutineContext.Key<ChatReplyAudioPresentation>
}

/** A retained range of PCM. The backing samples stay read-only during playback and recovery. */
internal class PcmSlice(
    private val samples: FloatArray,
    private val start: Int = 0,
    private val end: Int = samples.size,
) {
    init {
        require(start in 0..end && end <= samples.size)
    }

    val size: Int get() = end - start

    fun firstVoiceOffset(): Int {
        for (index in start until end) {
            if (abs(samples[index]) > 0.00001f) return index - start
        }
        return -1
    }

    fun remainingSamples(offset: Int): FloatArray =
        if (offset == 0 && start == 0 && end == samples.size) samples else samples.copyOfRange(start + offset, end)
}

/** Prepared PCM for one reply, with the original speech samples and shorter quiet pauses. */
internal class ChatReplyPcm private constructor(private val samples: FloatArray, val size: Int) {
    internal val retainedFrames: Int get() = samples.size
    /** Extend only the quiet tail; speech and its leading edge stay unchanged. */
    fun withMinimumTrailingPauseMillis(millis: Int): ChatReplyPcm {
        require(millis in 0..650)
        val missing = (millis * LamiPcmContract.SAMPLE_RATE / 1_000 - trailingQuietFrames()).coerceAtLeast(0)
        if (missing == 0) return this
        val extended = FloatArray(size + missing)
        samples.copyInto(extended, endIndex = size)
        return ChatReplyPcm(extended, extended.size)
    }

    fun trailingQuietFrames(): Int {
        var cursor = size
        while (cursor >= WINDOW && isQuiet(cursor - WINDOW, cursor)) cursor -= WINDOW
        return size - cursor
    }

    private fun isQuiet(start: Int, end: Int): Boolean {
        var energy = 0.0
        for (index in start until end) energy += samples[index].toDouble() * samples[index]
        return energy < QUIET_POWER * (end - start)
    }

    fun presentationFrame(): Long {
        val firstAudible = (0 until size).firstOrNull { abs(samples[it]) >= 0.01f } ?: 0
        return minOf(firstAudible + LamiPcmContract.SAMPLE_RATE / 25, size).toLong()
    }

    fun blocks(): Sequence<FloatArray> = sequence {
        for (start in 0 until size step LamiPcmContract.SAMPLE_RATE / 2) {
            yield(samples.copyOfRange(start, minOf(start + LamiPcmContract.SAMPLE_RATE / 2, size)))
        }
    }

    fun copyFrames(start: Int, end: Int): FloatArray = samples.copyOfRange(start, end)

    fun slice(start: Int, end: Int): PcmSlice = PcmSlice(samples, start, end)

    companion object {
        /** Copies completed streaming output without applying a second pacing pass. */
        fun recorded(parts: List<FloatArray>): ChatReplyPcm {
            val samples = FloatArray(parts.sumOf(FloatArray::size))
            var offset = 0
            for (part in parts) { part.copyInto(samples, offset); offset += part.size }
            return ChatReplyPcm(samples, samples.size)
        }

        private const val WINDOW = LamiPcmContract.SAMPLE_RATE / 100
        private const val MAX_PAUSE = 24 * WINDOW
        private const val LEADING_PAUSE = 2 * WINDOW
        private const val FADE = WINDOW / 2
        private const val QUIET_POWER = 0.00001
        private const val QUIET_GUARD = 8 * WINDOW
        private const val QUIET_FADE = WINDOW

        fun prepare(parts: List<FloatArray>, trailingPauseMillis: Int = 40): ChatReplyPcm =
            prepare(parts, trailingPauseMillis) {}

        fun prepare(parts: List<FloatArray>, trailingPauseMillis: Int = 40, onCut: (IntRange) -> Unit): ChatReplyPcm {
            require(trailingPauseMillis in 0..240)
            val trailingPause = LamiPcmContract.SAMPLE_RATE * trailingPauseMillis / 1_000
            val samples = FloatArray(parts.sumOf(FloatArray::size))
            require(samples.isNotEmpty()) { "Voice model returned no audio" }
            var copied = 0
            for (part in parts) {
                part.copyInto(samples, copied)
                copied += part.size
            }

            var source = 0
            var destination = 0
            var quietStart = -1
            fun cut(start: Int, end: Int) {
                onCut(start until end)
                val join = destination + start - source
                samples.copyInto(samples, destination, source, start)
                destination = join
                source = end
                fade(samples, maxOf(0, join - FADE), join, fadeIn = false)
                fade(samples, end, minOf(samples.size, end + FADE), fadeIn = true)
            }

            fun shortenQuiet(end: Int) {
                if (quietStart < 0) return
                val start = quietStart
                quietStart = -1
                val duration = end - start
                // Suppress short, low-level startup artifacts before sustained silence.
                val leading = start == 0 || start <= 5 * WINDOW && duration >= MAX_PAUSE &&
                    (0 until start).all { abs(samples[it]) < 0.03f }
                when {
                    leading && duration > LEADING_PAUSE -> cut(0, end - LEADING_PAUSE)
                    end == samples.size && duration > trailingPause -> cut(start + trailingPause, end)
                    duration > MAX_PAUSE -> cut(start + MAX_PAUSE / 2, end - MAX_PAUSE / 2)
                }
            }

            for (start in samples.indices step WINDOW) {
                val end = minOf(start + WINDOW, samples.size)
                var energy = 0.0
                for (index in start until end) {
                    val sample = samples[index].toDouble()
                    energy += sample * sample
                }
                if (energy < QUIET_POWER * (end - start)) {
                    if (quietStart < 0) quietStart = start
                } else {
                    shortenQuiet(start)
                }
            }
            require(quietStart != 0) { "Voice model returned no audible speech" }
            shortenQuiet(samples.size)
            samples.copyInto(samples, destination, source, samples.size)
            val size = destination + samples.size - source
            clearQuietInteriors(samples, size)
            fade(samples, 0, minOf(FADE, size), fadeIn = true)
            fade(samples, maxOf(0, size - FADE), size, fadeIn = false)
            return ChatReplyPcm(samples, size)
        }

        /** Quiet RMS is a pacing boundary, not digital silence. Keep weak final
         * consonants next to speech intact and clear only the interior of a rest.
         * No frames are removed, so layout pauses and synthesis alignment stay fixed.
         */
        private fun clearQuietInteriors(samples: FloatArray, size: Int) {
            var quietStart = -1
            fun clear(end: Int) {
                if (quietStart < 0) return
                val start = quietStart
                quietStart = -1
                // An internal closure or devoiced syllable is not a pause.
                if (start == 0 || end < size && end - start < 20 * WINDOW) return
                val left = start + QUIET_GUARD
                val right = if (end == size) end else end - QUIET_GUARD
                if (right - left < 2 * QUIET_FADE) return
                fade(samples, left, left + QUIET_FADE, fadeIn = false)
                val zeroEnd = if (end == size) right else right - QUIET_FADE
                samples.fill(0f, left + QUIET_FADE, zeroEnd)
                if (end < size) fade(samples, right - QUIET_FADE, right, fadeIn = true)
            }
            for (start in 0 until size step WINDOW) {
                val end = minOf(start + WINDOW, size)
                var energy = 0.0
                for (index in start until end) energy += samples[index].toDouble() * samples[index]
                if (energy < QUIET_POWER * (end - start)) {
                    if (quietStart < 0) quietStart = start
                } else clear(start)
            }
            clear(size)
        }

        private fun fade(samples: FloatArray, start: Int, end: Int, fadeIn: Boolean) {
            val span = (end - start - 1).coerceAtLeast(1)
            for (index in start until end) {
                val distance = if (fadeIn) index - start else end - 1 - index
                samples[index] *= distance.toFloat() / span
            }
        }
    }
}
