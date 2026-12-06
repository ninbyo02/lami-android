package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Same native CPU configuration as chat; vary only latent seed, not the speaker or PCM. */
class JapaneseReadingSeedInstrumentedTest {
    @Test fun comparesWordAndConnectedReadingSeeds() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("readingSeedProbe") == "true")
        val steps = args.getString("readingSeedSteps")?.toInt() ?: 5
        require(steps in listOf(5, 7))
        val seeds = (args.getString("readingSeeds") ?: "0,1,2,3,7,13,21,42").split(',').map(String::toInt)
        require(seeds.size in 1..16 && seeds.all { it >= 0 })
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val foreground = QwenBenchmarkForeground.launch(context)
        val directory = context.filesDir.resolve("diagnostics/reading-seeds-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val rows = JSONArray()
        try {
            withContext(Dispatchers.IO) {
                check(LamiSupertonicStreamingRuntime.loaded)
                val modelDirectory = context.filesDir.resolve("local_models/tts_audition/supertonic3/light5")
                fun path(name: String) = modelDirectory.resolve(name).absolutePath
                val engine = OfflineTts(config = OfflineTtsConfig(model = OfflineTtsModelConfig(
                    supertonic = OfflineTtsSupertonicModelConfig(
                        durationPredictor = path("duration_predictor.int8.onnx"), textEncoder = path("text_encoder.int8.onnx"),
                        vectorEstimator = path("vector_estimator.int8.onnx"), vocoder = path("vocoder.int8.onnx"),
                        ttsJson = path("tts.json"), unicodeIndexer = path("unicode_indexer.bin"), voiceStyle = path("voice.bin")),
                    numThreads = 6, provider = "cpu", debug = false), maxNumSentences = 1))
                try {
                    check(engine.sampleRate() == 44_100)
                    val fixtures = linkedMapOf("gloom-kanji" to "憂鬱", "gloom-hira" to "ゆううつ",
                        "gloom-kanji-context" to "憂鬱についてお話しします。", "gloom-hira-context" to "ゆううつについてお話しします。")
                    for (seed in seeds) for ((id, text) in fixtures) {
                        val started = SystemClock.elapsedRealtime()
                        val blocks = mutableListOf<FloatArray>()
                        val resampler = SupertonicAuditionResampler()
                        val config = GenerationConfig(speed = 1f, sid = 0, numSteps = steps, extra = mutableMapOf(
                            "lang" to "ja", "seed" to seed.toString(), "silence_duration" to "0",
                            "lami_vocoder_chunk_frames" to "8", "lami_vocoder_left_context" to "24", "lami_vocoder_tail_frames" to "32"))
                        val audio = engine.generateWithConfigAndCallback(text, config, LamiNativePcmCallback { chunk ->
                            resampler.append(chunk).takeIf { it.isNotEmpty() }?.let(blocks::add)
                        })
                        check(audio.sampleRate == 44_100)
                        resampler.finish().takeIf { it.isNotEmpty() }?.let(blocks::add)
                        val raw = mergeTtsSweepPcm(blocks)
                        val prepared = mergeTtsSweepPcm(ChatReplyPacing.prepare(text, blocks).blocks().toList())
                        val name = "$id-s$seed"
                        writeTtsSweepWav(directory.resolve("$name-raw.wav"), raw)
                        writeTtsSweepWav(directory.resolve("$name-prepared.wav"), prepared)
                        rows.put(JSONObject().put("id", name).put("source", text).put("input", text).put("seed", seed)
                            .put("raw", "$name-raw.wav").put("prepared", "$name-prepared.wav").put("raw_samples", raw.size)
                            .put("native_ms", SystemClock.elapsedRealtime() - started))
                        instrumentation.sendStatus(0, Bundle().apply { putString("reading_seed_progress", name) })
                    }
                } finally { engine.release() }
            }
        } finally { foreground.close() }
        val report = JSONObject().put("directory", directory.path).put("steps", steps).put("cases", rows)
            .put("scope", "Native phone CPU, same six-thread chat model and streaming vocoder, speed/gain one; seed42 parity must pass")
        directory.resolve("report.json").writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("reading_seed_report", report.toString()) })
    }
}
