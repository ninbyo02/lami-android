package io.github.ninbyo02.remotest

enum class RemoPlaybackProtocol { UNKNOWN, SONY_SIRC }

data class RemoPlaybackPlan(
    val original: RemoSignal,
    val signal: RemoSignal,
    val protocol: RemoPlaybackProtocol,
    val bitCount: Int?,
    val capturedFrameCount: Int,
    val validFrameCount: Int,
    val playbackFrameCount: Int,
    /** Complete SIRC value, in transmission/LSB-first order, only after full-train validation. */
    val commandBits: Int? = null,
) {
    val shortened: Boolean get() = signal != original
}

/**
 * Shortens only a verified train of identical Sony SIRC frames. Unknown signals stay unchanged.
 *
 * Sony uses 12/15/20 pulse-width bits, 600 us units and 45 ms start-to-start periods. Many remotes
 * send at least three frames; this keeps three rather than assuming that one frame is sufficient.
 * Source: Arduino-IRremote/src/ir_Sony.hpp, protocol constants and repeat discussion, lines 63-89.
 * https://github.com/Arduino-IRremote/Arduino-IRremote/blob/master/src/ir_Sony.hpp
 */
object RemoSignalPlayback {
    private const val PERIOD_US = 45_000
    private const val SINGLE_PRESS_FRAMES = 3
    private const val CAPTURE_OVERFLOW_MARK = 65_535
    private val SPACE_US = 400..850
    private val SHORT_MARK_US = 400..800
    private val LONG_MARK_US = 950..1_450

    fun singlePress(signal: RemoSignal): RemoSignal = analyze(signal).signal

    fun analyze(signal: RemoSignal): RemoPlaybackPlan {
        // Frequency alone is insufficient, but reject carriers outside 40 kHz +/- 10% first.
        // Early Remo captures of this remote report 36 kHz, while later captures report 39 kHz.
        if (signal.format != "us" || signal.freq !in 36..44) return unchanged(signal)

        val candidates = splitFrames(signal.data)
        val frames = candidates.map { decodeFrame(it) ?: return unchanged(signal) }
        if (frames.isEmpty()) return unchanged(signal)
        val first = frames.first()
        // Check every frame, including damaged-but-recognizable frames, so macros or multiple
        // different commands are never shortened merely because their first frames look alike.
        if (frames.any { it.bitCount != first.bitCount || it.bits != first.bits }) return unchanged(signal)
        // The final frame may have no recorded trailing OFF interval, so cadence alone cannot
        // reject an excessively long tail. Apply the same minimum-OFF budget to every frame.
        if (frames.any { it.durationUs > PERIOD_US - 5_000 }) return unchanged(signal)
        if (frames.any { frame ->
                frame.gapAfter != null && frame.durationUs + frame.gapAfter !in 42_000L..48_000L
            }) return unchanged(signal)

        val cleanFrames = frames.filter { it.clean }
        if (cleanFrames.size < SINGLE_PRESS_FRAMES) return unchanged(signal)
        if (frames.size <= SINGLE_PRESS_FRAMES) {
            return RemoPlaybackPlan(signal, signal, RemoPlaybackProtocol.SONY_SIRC, first.bitCount,
                frames.size, cleanFrames.size, frames.size, first.bits)
        }

        val selected = cleanFrames.take(SINGLE_PRESS_FRAMES)
        // Keep the measured mark/space timings and original carrier. Set only inter-frame gaps
        // to the protocol period, including a final OFF interval: three periods total 135 ms.
        val shortenedData = buildList {
            selected.forEach { frame ->
                val gap = PERIOD_US - frame.durationUs
                if (gap < 5_000) return unchanged(signal)
                addAll(frame.intervals)
                add(gap.toInt())
            }
        }
        val shortened = signal.copy(data = shortenedData)
        return RemoPlaybackPlan(signal, shortened, RemoPlaybackProtocol.SONY_SIRC, first.bitCount,
            frames.size, cleanFrames.size, SINGLE_PRESS_FRAMES, first.bits)
    }

    private fun unchanged(signal: RemoSignal) = RemoPlaybackPlan(
        signal, signal, RemoPlaybackProtocol.UNKNOWN, null, 0, 0, 0,
    )

    /** Every array starts with a mark; only long OFF intervals can delimit frames. */
    private fun splitFrames(data: List<Int>): List<Candidate> = buildList {
        var start = 0
        data.indices.forEach { index ->
            if (index % 2 == 1 && data[index] >= 5_000) {
                add(Candidate(data.subList(start, index), data[index]))
                start = index + 1
            }
        }
        if (start < data.size) add(Candidate(data.subList(start, data.size), null))
    }

    private fun decodeFrame(candidate: Candidate): Frame? {
        val raw = candidate.intervals
        if (raw.size < 25 || raw.size % 2 == 0 || raw[0] !in 2_000..2_800) return null
        val normalized = raw.toMutableList()
        var clean = true
        var markIndex = 2
        while (markIndex < normalized.size) {
            if (normalized[markIndex] == CAPTURE_OVERFLOW_MARK) {
                // Observed Remo captures insert 65535-us marks inside an otherwise normal OFF
                // interval. Rejoin the two OFF pieces only to recognize the full command train.
                // Such a frame is never selected for transmission.
                if (markIndex + 1 >= normalized.size) return null
                val before = normalized[markIndex - 1]
                val after = normalized[markIndex + 1]
                if (before !in 0..850 || after !in 0..850 || before + after !in SPACE_US) return null
                normalized[markIndex - 1] = before + after
                normalized.removeAt(markIndex + 1)
                normalized.removeAt(markIndex)
                clean = false
            } else {
                markIndex += 2
            }
        }
        val bitCount = (normalized.size - 1) / 2
        if (bitCount !in listOf(12, 15, 20)) return null
        if (normalized.indices.any { it % 2 == 1 && normalized[it] !in SPACE_US }) return null
        var bits = 0
        for (bit in 0 until bitCount) {
            when (normalized[2 + bit * 2]) {
                in SHORT_MARK_US -> Unit
                in LONG_MARK_US -> bits = bits or (1 shl bit)
                else -> return null
            }
        }
        return Frame(raw, normalized.sumOf { it.toLong() }, candidate.gapAfter, bitCount, bits, clean)
    }

    private data class Candidate(val intervals: List<Int>, val gapAfter: Int?)
    private data class Frame(
        val intervals: List<Int>,
        val durationUs: Long,
        val gapAfter: Int?,
        val bitCount: Int,
        val bits: Int,
        val clean: Boolean,
    )
}
