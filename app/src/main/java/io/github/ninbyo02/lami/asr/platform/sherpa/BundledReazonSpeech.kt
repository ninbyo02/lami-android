package io.github.ninbyo02.lami.asr.platform.sherpa

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineRecognizer

/** In-memory, independent Japanese ASR for wake verification and the subsequent command. */
internal class BundledReazonSpeech(private val context: Context, verification: Boolean = false) : AutoCloseable {
    private val recognizer = OfflineRecognizer(
        assetManager = context.assets,
        config = reazonSpeechConfig { "$BUNDLED_REAZON_ASSETS/$it" }.apply {
            modelConfig.numThreads = 2
            if (verification) {
                decodingMethod = "modified_beam_search"
                maxActivePaths = 8
                hotwordsScore = 1.5f
            }
        },
    )
    private val hotwordTokens by lazy {
        context.assets.open("$BUNDLED_REAZON_ASSETS/tokens.txt").bufferedReader().useLines { lines ->
            lines.map { it.substringBefore('\t').substringBefore(' ') }.toHashSet()
        }
    }

    fun recognize(pcm: FloatArray, spellings: List<String> = emptyList()): String {
        // Contextual bias accepts a slash-separated list of known Japanese tokens. Keep
        // unrecognized characters and keyword syntax out of the native decoder.
        val hotwords = if (spellings.isEmpty()) "" else {
            spellings.filter { spelling -> spelling.all { char ->
                val script = Character.UnicodeScript.of(char.code)
                (script in setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA) || char == 'ー') && char.toString() in hotwordTokens
            } }.joinToString("/")
        }
        val stream = if (hotwords.isBlank()) recognizer.createStream() else recognizer.createStream(hotwords)
        return try {
            stream.acceptWaveform(pcm, 16_000)
            recognizer.decode(stream)
            recognizer.getResult(stream).text.trim().take(512)
        } finally {
            stream.release()
        }
    }

    override fun close() = recognizer.release()
}
