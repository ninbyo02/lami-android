package io.github.ninbyo02.lami.ui.screens.home

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import io.github.ninbyo02.lami.asr.platform.sherpa.BUNDLED_REAZON_ASSETS
import io.github.ninbyo02.lami.asr.platform.sherpa.reazonSpeechConfig
import io.github.ninbyo02.lami.tts.SpeechQualityRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Uses only the verified caller's PCM, kept in memory by the capture. */
internal class LiveFollowUpRecognizer(private val assets: AssetManager) : AutoCloseable {
    private var engine: OfflineRecognizer? = null
    private var unavailable = false

    suspend fun recognize(samples: FloatArray): ChatLiveSpeechResult = withContext(Dispatchers.Default) {
        if (unavailable) return@withContext ChatLiveSpeechResult.Unavailable
        SpeechQualityRuntime.prioritize().use {
            try {
                val recognizer = engine ?: load().also { engine = it }
                ensureActive()
                // VAD trims the buffer to speech. Supply context for the first and last phonemes.
                val input = FloatArray(LEADING_SAMPLES + samples.size + TRAILING_SAMPLES)
                samples.copyInto(input, destinationOffset = LEADING_SAMPLES)
                try {
                    val stream = recognizer.createStream(FOLLOW_UP_HOTWORDS)
                    try {
                        stream.acceptWaveform(input, ChatLiveSpeechAudioSource.SAMPLE_RATE)
                        recognizer.decode(stream)
                        ensureActive()
                        val text = recognizer.getResult(stream).text.trim()
                        if (text.isEmpty()) ChatLiveSpeechResult.NoSpeech
                        else ChatLiveSpeechResult.Recognized(text)
                    } finally {
                        stream.release()
                    }
                } finally {
                    input.fill(0f)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                unavailable = true
                ChatLiveSpeechResult.Unavailable
            } catch (_: LinkageError) {
                unavailable = true
                ChatLiveSpeechResult.Unavailable
            }
        }
    }

    private fun load(): OfflineRecognizer {
        val config = reazonSpeechConfig { name ->
            val path = "$BUNDLED_REAZON_ASSETS/$name"
            assets.open(path).use { } // Check for missing assets before entering native code.
            path
        }.apply {
            decodingMethod = "modified_beam_search"
            maxActivePaths = 4
            hotwordsScore = 1.0f
        }
        return OfflineRecognizer(assets, config)
    }

    override fun close() {
        engine?.release()
        engine = null
    }

    private companion object {
        const val LEADING_SAMPLES = 1_600 // 100 ms at 16 kHz.
        const val TRAILING_SAMPLES = 3_200
        val FOLLOW_UP_HOTWORDS = listOf("要点", "具体例", "理由")
            .joinToString("/") { it.asSequence().joinToString(" ") }
    }
}
