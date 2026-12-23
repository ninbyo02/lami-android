package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.vad.VadEngine
import io.github.ninbyo02.lami.asr.foundation.vad.VadEvent
import io.github.ninbyo02.lami.asr.platform.sherpa.SileroCommandVad
import kotlin.math.sqrt

/** Require speech-like signal evidence before allowing a neural VAD start to begin a HAAS request. */
internal class HaasLiveVad(private val neuralVad: VadEngine) : VadEngine {
    private val recent = BooleanArray(10) // 200 ms, including the frames before Silero confirms speech.
    private var next = 0
    private var evidenceCount = 0
    private var speaking = false
    private var noiseRms = 0.0
    private var weakFrames = 0

    override fun accept(frame: Pcm16Frame): VadEvent {
        val signal = speechSignal(frame)
        val event = neuralVad.accept(frame)
        val detected = event == VadEvent.SpeechStarted || event == VadEvent.Speech
        if (!speaking && (!detected || !signal.speechShape)) {
            // Learn stationary microphone noise while avoiding a rapid rise during the
            // first voiced frames of a real question.
            val adaptation = when {
                signal.rms < noiseRms -> 0.2
                signal.speechShape -> 0.025
                else -> 0.1
            }
            noiseRms += (signal.rms - noiseRms) * adaptation
        }
        val minimumRms = if (speaking) maxOf(60.0, noiseRms * 1.25) else maxOf(80.0, noiseRms * 1.5)
        if (recent[next]) evidenceCount--
        recent[next] = signal.speechShape && signal.rms >= minimumRms
        if (recent[next]) evidenceCount++
        next = (next + 1) % recent.size

        weakFrames = if (speaking && evidenceCount == 0) weakFrames + 1 else 0
        return when {
            detected && !speaking && evidenceCount >= 3 -> {
                speaking = true
                VadEvent.SpeechStarted
            }
            detected && speaking && weakFrames >= 10 -> {
                // About 400 ms without a speech-shaped frame is sufficient to release
                // a false start held open by stationary or broadband noise.
                neuralVad.reset()
                clearEvidence()
                VadEvent.SpeechEnded
            }
            detected && speaking -> VadEvent.Speech
            event == VadEvent.SpeechEnded -> {
                val wasSpeaking = speaking
                clearEvidence()
                if (wasSpeaking) VadEvent.SpeechEnded else VadEvent.Silence
            }
            else -> VadEvent.Silence
        }
    }

    override fun reset() {
        neuralVad.reset()
        clearEvidence()
        noiseRms = 0.0
    }

    override fun close() {
        clearEvidence()
        noiseRms = 0.0
        neuralVad.close()
    }

    private fun clearEvidence() {
        recent.fill(false)
        next = 0
        evidenceCount = 0
        speaking = false
        weakFrames = 0
    }

    private data class SpeechSignal(val rms: Double, val speechShape: Boolean)

    private fun speechSignal(frame: Pcm16Frame): SpeechSignal {
        val samples = frame.copySamples()
        try {
            var sum = 0.0
            var squares = 0.0
            var differenceEnergy = 0.0
            var previous = samples.first().toDouble()
            for (sample in samples) {
                val value = sample.toDouble()
                sum += value
                squares += value * value
                val difference = value - previous
                differenceEnergy += difference * difference
                previous = value
            }
            // Remove the DC component, then reject broadband random noise whose adjacent
            // samples are uncorrelated. Once speech starts, unvoiced consonants pass through.
            val centeredEnergy = (squares - sum * sum / samples.size).coerceAtLeast(0.0)
            return SpeechSignal(sqrt(centeredEnergy / samples.size), differenceEnergy <= centeredEnergy * 1.1)
        } finally {
            samples.fill(0)
        }
    }

    companion object {
        fun open(context: Context): HaasLiveVad = HaasLiveVad(
            SileroCommandVad(context, threshold = 0.65f, minSpeechDuration = 0.12f),
        )
    }
}
