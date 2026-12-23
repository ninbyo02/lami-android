package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.vad.EnergyVadEngine
import io.github.ninbyo02.lami.asr.foundation.vad.VadEngine
import io.github.ninbyo02.lami.asr.foundation.vad.VadEvent
import kotlin.math.abs

internal data class LiveSpeechActivity(val speaking: Boolean, val heldVowel: Boolean = false)

/** Assemble 20 ms PCM16 frames even when AudioRecord splits a sample or a frame across reads. */
internal class ChatLiveSpeechActivityDetector(
    private val speakerAudio: LiveSpeakerAudio? = null,
    private val vad: VadEngine = EnergyVadEngine(startConfirmationFrames = 2, endConfirmationFrames = 5),
) : AutoCloseable {
    private val tail = LiveHeldVowelDetector()
    private val samples = ShortArray(320)
    private var sampleCount = 0
    private var lowByte: Int? = null

    fun accept(bytes: ByteArray, count: Int): LiveSpeechActivity? {
        require(count in 0..minOf(bytes.size, 640))
        var activity: LiveSpeechActivity? = null
        for (index in 0 until count) {
            val low = lowByte
            if (low == null) {
                lowByte = bytes[index].toInt() and 0xff
            } else {
                samples[sampleCount++] = (low or (bytes[index].toInt() shl 8)).toShort()
                lowByte = null
                if (sampleCount == samples.size) {
                    val frame = Pcm16Frame(16_000, samples)
                    val event = try { vad.accept(frame) } finally { frame.zeroizeUndelivered() }
                    speakerAudio?.accept(samples, event)
                    activity = when (event) {
                        VadEvent.SpeechStarted -> {
                            tail.reset()
                            tail.accept(samples)
                            LiveSpeechActivity(speaking = true)
                        }
                        VadEvent.Speech -> { tail.accept(samples); activity }
                        VadEvent.SpeechEnded -> LiveSpeechActivity(speaking = false, heldVowel = tail.held)
                        VadEvent.Silence -> activity
                    }
                    sampleCount = 0
                }
            }
        }
        return activity
    }

    override fun close() {
        samples.fill(0)
        tail.reset()
        lowByte = null
        vad.close()
    }
}

/** A steady voiced tail is weak evidence that the speaker is holding the floor. */
private class LiveHeldVowelDetector {
    private val pcm = DoubleArray(2 * FRAME)
    private var previousFrame = false
    private var run = 0
    private var referencePeriod = 0
    private var peakPower = 0.0
    private var quietFrames = 0
    var held = false
        private set

    fun reset() {
        pcm.fill(0.0)
        previousFrame = false
        run = 0
        quietFrames = 0
        held = false
    }

    fun accept(samples: ShortArray) {
        pcm.copyInto(pcm, startIndex = FRAME)
        var sum = 0.0
        var squares = 0.0
        // Average each group of four samples before measuring periodicity at 4 kHz.
        for (i in 0 until FRAME) {
            val j = 4 * i
            val value = (samples[j] + samples[j + 1] + samples[j + 2] + samples[j + 3]) * 0.25
            pcm[FRAME + i] = value
            sum += value
            squares += value * value
        }
        val hadPrevious = previousFrame
        previousFrame = true
        val power = squares - sum * sum / FRAME
        if (power < FRAME * 350.0 * 350.0) {
            // The VAD confirms silence after several frames. Keep the last voiced
            // decision through that confirmation, but don't count the gap as voicing.
            run = 0
            if (++quietFrames > 4) held = false
            return
        }
        quietFrames = 0
        val period = if (hadPrevious) voicedPeriod(sum, power) else 0
        if (period == 0) {
            run = 0
            held = false
            return
        }
        if (run == 0 || abs(period - referencePeriod) > maxOf(1, referencePeriod / 10)) {
            referencePeriod = period
            run = 0
            peakPower = power
        }
        run++
        peakPower = maxOf(peakPower, power)
        held = run >= 14 && power >= peakPower * 0.45
    }

    private fun voicedPeriod(sum: Double, power: Double): Int {
        var bestPeriod = 0
        var bestScore = 0.62 // Squared normalized correlation, about 0.79 unsquared.
        for (period in 9..53) { // Approximately 75–440 Hz.
            var delayedSum = 0.0
            var delayedSquares = 0.0
            var dot = 0.0
            for (i in FRAME until 2 * FRAME) {
                val delayed = pcm[i - period]
                delayedSum += delayed
                delayedSquares += delayed * delayed
                dot += pcm[i] * delayed
            }
            val cross = dot - sum * delayedSum / FRAME
            val delayedPower = delayedSquares - delayedSum * delayedSum / FRAME
            if (cross <= 0 || delayedPower <= 0) continue
            val score = cross * cross / (power * delayedPower)
            // Prefer the shorter period when integer multiples have similar scores.
            if (score > bestScore + 0.025) {
                bestPeriod = period
                bestScore = score
            }
        }
        return bestPeriod
    }

    private companion object {
        const val FRAME = 80 // 20 ms at 4 kHz.
    }
}
