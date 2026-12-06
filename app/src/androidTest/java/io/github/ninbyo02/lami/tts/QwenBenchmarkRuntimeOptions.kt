package io.github.ninbyo02.lami.tts

import android.os.Bundle
import org.json.JSONObject

/** Per-test overrides restored even when model loading or generation fails. */
internal class QwenBenchmarkRuntimeOptions private constructor(
    private val samplerTopK: Int,
    private val waveformPrecision: String,
    private val waveformThreads: Int,
    private val predictorThreads: Int,
) {
    fun recordRequested(report: JSONObject) {
        report.put("sampler_top_k", samplerTopK)
            .put("waveform_requested_precision", waveformPrecision)
            .put("waveform_requested_threads", waveformThreads)
            .put("predictor_requested_threads", predictorThreads)
    }

    fun install(): AutoCloseable {
        val values = linkedMapOf(
            "lami.qwen.realtime.topK" to samplerTopK.toString(),
            LamiQwenRealtimeAssets.WAVEFORM_PROPERTY to waveformPrecision,
            "lami.qwen.realtime.waveformThreads" to waveformThreads.toString(),
            LamiQwenRealtimePredictorStage.THREADS_PROPERTY to predictorThreads.toString(),
        )
        val previous = values.keys.associateWith(System::getProperty)
        val restoration = AutoCloseable {
            previous.forEach { (key, value) ->
                if (value == null) System.clearProperty(key) else System.setProperty(key, value)
            }
        }
        try {
            values.forEach { (key, value) -> System.setProperty(key, value) }
        } catch (failure: Throwable) {
            runCatching { restoration.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        return restoration
    }

    companion object {
        fun from(arguments: Bundle, prefix: String, allowSamplerOverride: Boolean): QwenBenchmarkRuntimeOptions {
            fun integer(suffix: String, default: Int, allowed: IntRange): Int =
                arguments.getString(prefix + suffix)?.let { value ->
                    requireNotNull(value.toIntOrNull()) { "$prefix$suffix must be an integer" }
                        .also { require(it in allowed) { "$prefix$suffix must be in $allowed" } }
                } ?: default
            val precision = arguments.getString(prefix + "Waveform") ?: LamiQwenRealtimeAssets.DEFAULT_WAVEFORM_SELECTOR
            require(precision in setOf("fp32", "fp16", "gpu_fp32")) {
                "${prefix}Waveform must be fp32, fp16 or gpu_fp32"
            }
            return QwenBenchmarkRuntimeOptions(
                samplerTopK = if (allowSamplerOverride) integer("TopK", 50, 1..50) else 50,
                waveformPrecision = precision,
                waveformThreads = integer("WaveformThreads", 2, 1..8),
                predictorThreads = integer("PredictorThreads", 4, 1..4),
            )
        }
    }
}
