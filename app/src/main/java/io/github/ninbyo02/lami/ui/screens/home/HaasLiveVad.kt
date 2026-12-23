package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.vad.VadEngine
import io.github.ninbyo02.lami.asr.foundation.vad.VadEvent
import io.github.ninbyo02.lami.asr.platform.sherpa.SileroCommandVad

/** Require speech-like signal evidence before allowing a neural VAD start to begin a HAAS request. */
internal class HaasLiveVad(private val neuralVad: VadEngine) : VadEngine {
    private val recent = BooleanArray(10) // 200 ms, including the frames before Silero confirms speech.
    private var next = 0
    private var evidenceCount = 0
    private var speaking = false

    override fun accept(frame: Pcm16Frame): VadEvent {
        if (recent[next]) evidenceCount--
        recent[next] = hasSpeechShape(frame)
        if (recent[next]) evidenceCount++
        next = (next + 1) % recent.size

        val event = neuralVad.accept(frame)
        val detected = event == VadEvent.SpeechStarted || event == VadEvent.Speech
        return when {
            detected && !speaking && evidenceCount >= 3 -> {
                speaking = true
                VadEvent.SpeechStarted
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
    }

    override fun close() {
        clearEvidence()
        neuralVad.close()
    }

    private fun clearEvidence() {
        recent.fill(false)
        next = 0
        evidenceCount = 0
        speaking = false
    }

    private fun hasSpeechShape(frame: Pcm16Frame): Boolean {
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
            val centeredEnergy = squares - sum * sum / samples.size
            return centeredEnergy >= samples.size * 80.0 * 80.0 && differenceEnergy <= centeredEnergy * 1.1
        } finally {
            samples.fill(0)
        }
    }

    companion object {
        fun open(context: Context): HaasLiveVad = HaasLiveVad(
            SileroCommandVad(context, threshold = 0.5f, minSpeechDuration = 0.12f),
        )
    }
}
