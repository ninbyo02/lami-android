package io.github.ninbyo02.lami.asr.platform.sherpa

import android.content.Context
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.vad.VadEngine
import io.github.ninbyo02.lami.asr.foundation.vad.VadEvent

/** Local speech detection for the built-in microphone during a wake-initiated command. */
internal class SileroCommandVad(
    context: Context,
    threshold: Float = 0.35f,
    minSpeechDuration: Float = 0.08f,
) : VadEngine {
    private val vad = Vad(
        assetManager = context.assets,
        config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "wake_word/silero_vad.onnx",
                threshold = threshold,
                minSpeechDuration = minSpeechDuration,
                minSilenceDuration = 0.15f,
                windowSize = 512,
                maxSpeechDuration = 30f,
            ),
            sampleRate = 16_000,
            numThreads = 1,
            provider = "cpu",
        ),
    )
    private val pcm = FloatArray(320)
    private var inSpeech = false

    override fun accept(frame: Pcm16Frame): VadEvent {
        require(frame.sampleRateHz == 16_000 && frame.sampleCount == pcm.size)
        val samples = frame.copySamples()
        try {
            for (index in samples.indices) pcm[index] = samples[index] / 32768f
            vad.acceptWaveform(pcm)
        } finally {
            samples.fill(0)
            pcm.fill(0f)
        }
        val detected = vad.isSpeechDetected()
        // The existing endpoint policy owns the actual command PCM and silence duration.
        while (!vad.empty()) vad.pop()
        val event = when {
            detected && !inSpeech -> VadEvent.SpeechStarted
            detected -> VadEvent.Speech
            inSpeech -> VadEvent.SpeechEnded
            else -> VadEvent.Silence
        }
        inSpeech = detected
        return event
    }

    override fun reset() {
        vad.reset()
        inSpeech = false
        pcm.fill(0f)
    }

    override fun close() {
        pcm.fill(0f)
        vad.release()
    }
}
