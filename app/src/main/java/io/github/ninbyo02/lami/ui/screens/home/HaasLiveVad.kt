package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.vad.VadEngine
import io.github.ninbyo02.lami.asr.foundation.vad.VadEvent
import io.github.ninbyo02.lami.asr.platform.sherpa.SileroCommandVad
import kotlin.math.sqrt

/** Require speech-like signal evidence before allowing a neural VAD start to begin a HAAS request. */
internal class HaasLiveVad(
    private val neuralVad: VadEngine,
    private val minimumStartPeakRms: Double = 0.0,
) : VadEngine {
    private val recent = BooleanArray(10) // 200 ms, including the frames before Silero confirms speech.
    private val recentRms = DoubleArray(recent.size)
    private var next = 0
    private var evidenceCount = 0
    private var speaking = false
    private var noiseRms = 0.0
    private var weakFrames = 0
    private var speechPeakRms = 0.0
    private var framesSeen = 0

    override fun accept(frame: Pcm16Frame): VadEvent {
        val signal = speechSignal(frame)
        val event = neuralVad.accept(frame)
        val detected = event == VadEvent.SpeechStarted || event == VadEvent.Speech
        framesSeen++
        if (!speaking && !detected && signal.speechShape) {
            // Learn stationary microphone noise while avoiding a rapid rise during the
            // first voiced frames. Broadband noise already fails the shape check.
            val adaptation = if (signal.rms < noiseRms) 0.2 else 0.025
            noiseRms += (signal.rms - noiseRms) * adaptation
        }
        if (speaking) {
            speechPeakRms *= 0.995
            if (signal.speechShape) speechPeakRms = maxOf(speechPeakRms, signal.rms)
        }
        // A quiet tail must not keep a loud spoken utterance open for another 10-second
        // HAAS window. The slowly decaying peak also permits quieter following words.
        val minimumRms = if (speaking) maxOf(70.0, noiseRms * 1.4, speechPeakRms * 0.18)
            else maxOf(100.0, noiseRms * 2.0)
        if (recent[next]) evidenceCount--
        recent[next] = signal.speechShape && signal.rms >= minimumRms
        recentRms[next] = if (recent[next]) signal.rms else 0.0
        if (recent[next]) evidenceCount++
        next = (next + 1) % recent.size

        weakFrames = if (speaking && evidenceCount == 0) weakFrames + 1 else 0
        return when {
            detected && !speaking && framesSeen >= 8 && evidenceCount >= 4 &&
                recentRms.count { it >= minimumStartPeakRms } >= 2 -> {
                speaking = true
                speechPeakRms = signal.rms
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
        framesSeen = 0
    }

    override fun close() {
        clearEvidence()
        noiseRms = 0.0
        framesSeen = 0
        neuralVad.close()
    }

    private fun clearEvidence() {
        recent.fill(false)
        recentRms.fill(0.0)
        next = 0
        evidenceCount = 0
        speaking = false
        weakFrames = 0
        speechPeakRms = 0.0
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
        fun open(context: Context, phoneScreenCapture: Boolean = false): HaasLiveVad = HaasLiveVad(
            SileroCommandVad(context, threshold = 0.65f, minSpeechDuration = 0.12f),
            // A phone screen conversation also needs evidence of nearby speech.
            // Quiet room input can have convincing neural VAD probabilities.
            minimumStartPeakRms = if (phoneScreenCapture) 500.0 else 0.0,
        )
    }
}
