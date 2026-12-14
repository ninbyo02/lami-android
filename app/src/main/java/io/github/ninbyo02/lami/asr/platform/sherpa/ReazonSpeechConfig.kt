package io.github.ninbyo02.lami.asr.platform.sherpa

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import io.github.ninbyo02.lami.asr.foundation.model.ModelFileRole
import io.github.ninbyo02.lami.asr.platform.model.ReazonSpeechModel

internal const val BUNDLED_REAZON_ASSETS = "speech_quality/asr"

internal fun reazonSpeechConfig(path: (String) -> String): OfflineRecognizerConfig {
    val model = ReazonSpeechModel.manifest
    fun file(role: ModelFileRole) = path(model.filesByRole.getValue(role).relativePath)
    return OfflineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = model.sampleRateHz, featureDim = 80),
        modelConfig = OfflineModelConfig(
            transducer = OfflineTransducerModelConfig(
                encoder = file(ModelFileRole.ENCODER),
                decoder = file(ModelFileRole.DECODER),
                joiner = file(ModelFileRole.JOINER),
            ),
            tokens = file(ModelFileRole.TOKENS),
            numThreads = 1, provider = "cpu", modelingUnit = "cjkchar",
        ),
        decodingMethod = "greedy_search",
    )
}
