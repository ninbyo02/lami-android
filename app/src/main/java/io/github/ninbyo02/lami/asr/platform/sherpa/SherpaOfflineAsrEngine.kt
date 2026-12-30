package io.github.ninbyo02.lami.asr.platform.sherpa

import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.asr.foundation.asr.AsrEngine
import io.github.ninbyo02.lami.asr.foundation.asr.AsrEvent
import io.github.ninbyo02.lami.asr.foundation.asr.AsrResult
import io.github.ninbyo02.lami.asr.foundation.asr.AsrSession
import io.github.ninbyo02.lami.asr.foundation.asr.VerifiedModel
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.model.ModelFileRole
import io.github.ninbyo02.lami.asr.foundation.transcript.TranscriptOrigin
import io.github.ninbyo02.lami.asr.foundation.transcript.TranscriptRevision
import io.github.ninbyo02.lami.asr.foundation.transcript.TranscriptTiming

internal class SherpaOfflineAsrEngine(
    private val createRecognizer: (VerifiedModel) -> SherpaOfflineRecognizer = ::createSherpaRecognizer,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
) : AsrEngine {
    // Keep one warm recognizer and buffer for sequential utterances. Active sessions own theirs.
    private var idle: OfflineSessionResources? = null
    private var closed = false

    override suspend fun open(model: VerifiedModel): AsrSession = synchronized(this) {
        check(!closed) { "offline ASR engine is closed" }
        val cached = idle
        val resources = if (cached != null && cached.isReusable && cached.fingerprint == model.contentFingerprint) {
            cached
        } else {
            releaseIdle()
            OfflineSessionResources(
                fingerprint = model.contentFingerprint,
                pcm = ShortArray(MAX_SESSION_SAMPLES),
                recognizer = createRecognizer(model),
            )
        }
        idle = null
        SherpaOfflineAsrSession(resources, model.id, model.version, elapsedRealtime, ::recycle)
    }

    override fun close() = synchronized(this) {
        closed = true
        releaseIdle()
    }

    @Synchronized
    private fun recycle(resources: OfflineSessionResources) {
        if (!closed && idle == null && resources.isReusable) {
            idle = resources
        } else {
            resources.close()
        }
    }

    private fun releaseIdle() {
        idle?.close()
        idle = null
    }
}

private class OfflineSessionResources(
    val fingerprint: String,
    val pcm: ShortArray,
    val recognizer: SherpaOfflineRecognizer,
) {
    var isReusable = true
        private set

    fun close() {
        // A release attempt retires the recognizer even if its release needs to be retried.
        isReusable = false
        recognizer.close()
    }
}

private class SherpaOfflineAsrSession(
    resources: OfflineSessionResources,
    private val modelId: String,
    private val modelVersion: String,
    private val elapsedRealtime: () -> Long,
    private val releaseResources: (OfflineSessionResources) -> Unit,
) : AsrSession {
    private var resources: OfflineSessionResources? = resources
    private var sampleCount = 0
    private var startedAtMillis: Long? = null
    private var terminal = false

    override suspend fun accept(frame: Pcm16Frame): List<AsrEvent> {
        val pcm = activeResources().pcm
        require(frame.sampleRateHz == SAMPLE_RATE_HZ) {
            "offline ASR sample rate is unsupported"
        }
        check(frame.sampleCount <= pcm.size - sampleCount) {
            "offline ASR utterance exceeds hard limit"
        }
        if (startedAtMillis == null) startedAtMillis = elapsedRealtime()
        val samples = frame.copySamples()
        try {
            samples.copyInto(pcm, destinationOffset = sampleCount)
            sampleCount += samples.size
        } finally {
            samples.fill(0)
        }
        return emptyList()
    }

    override suspend fun finish(): AsrResult {
        val active = activeResources()
        check(sampleCount > 0) { "offline ASR session has no speech" }
        terminal = true
        val acceptedSampleCount = sampleCount
        val samples = FloatArray(acceptedSampleCount)
        for (index in 0 until acceptedSampleCount) {
            samples[index] = active.pcm[index] / PCM_SCALE
        }
        zeroizePcm(active.pcm)

        val text = try {
            active.recognizer.transcribe(samples).trim()
        } finally {
            samples.fill(0.0f)
        }
        check(text.isNotBlank()) { "offline ASR produced an empty transcript" }
        val started = checkNotNull(startedAtMillis)
        val durationMillis =
            acceptedSampleCount.toLong() * MILLIS_PER_SECOND / SAMPLE_RATE_HZ
        val transcript = TranscriptRevision.final(
            text = text,
            timing = TranscriptTiming(started, started + durationMillis),
            confidence = null,
            origin = TranscriptOrigin(
                backend = "sherpa-onnx-offline",
                modelId = modelId,
                modelVersion = modelVersion,
            ),
        )
        return AsrResult(text, transcript)
    }

    override fun cancel() {
        if (terminal) return
        terminal = true
        zeroizePcm(checkNotNull(resources).pcm)
    }

    override fun close() {
        val owned = resources ?: return
        terminal = true
        zeroizePcm(owned.pcm)
        releaseResources(owned)
        resources = null
    }

    private fun activeResources(): OfflineSessionResources {
        check(!terminal) { "offline ASR session is terminal" }
        return checkNotNull(resources)
    }

    private fun zeroizePcm(pcm: ShortArray) {
        pcm.fill(0)
        sampleCount = 0
    }
}

internal interface SherpaOfflineRecognizer : AutoCloseable {
    fun transcribe(samples: FloatArray): String
}

private fun createSherpaRecognizer(model: VerifiedModel): SherpaOfflineRecognizer {
    val recognizer = try {
        if (BuildConfig.DEBUG) Log.i("LamiAsr", "native stage=open_begin")
        OfflineRecognizer(config = recognizerConfig(model))
    } catch (failure: Throwable) {
        if (BuildConfig.DEBUG) {
            Log.e("LamiAsr", "native stage=open_failed type=${failure.javaClass.simpleName} cause=${failure.cause?.javaClass?.simpleName}")
        }
        throw failure
    }
    if (BuildConfig.DEBUG) Log.i("LamiAsr", "native stage=open_complete")

    return object : SherpaOfflineRecognizer {
        override fun transcribe(samples: FloatArray): String {
            val stream = recognizer.createStream()
            try {
                stream.acceptWaveform(samples, SAMPLE_RATE_HZ)
                recognizer.decode(stream)
                return recognizer.getResult(stream).text
            } finally {
                stream.release()
            }
        }

        override fun close() {
            recognizer.release()
        }
    }
}

private fun recognizerConfig(model: VerifiedModel): OfflineRecognizerConfig {
    val modelConfig = OfflineModelConfig().apply {
        transducer = OfflineTransducerModelConfig(
            encoder = model.fileFor(ModelFileRole.ENCODER).toString(),
            decoder = model.fileFor(ModelFileRole.DECODER).toString(),
            joiner = model.fileFor(ModelFileRole.JOINER).toString(),
        )
        tokens = model.fileFor(ModelFileRole.TOKENS).toString()
        numThreads = 4
        provider = "cpu"
        modelingUnit = "cjkchar"
    }
    return OfflineRecognizerConfig().apply {
        featConfig = FeatureConfig(
            sampleRate = SAMPLE_RATE_HZ,
            featureDim = 80,
            dither = 0.0f,
        )
        this.modelConfig = modelConfig
        decodingMethod = "greedy_search"
    }
}

private const val SAMPLE_RATE_HZ = 16_000
private const val MAX_SESSION_SAMPLES = SAMPLE_RATE_HZ * 30
private const val MILLIS_PER_SECOND = 1_000
private const val PCM_SCALE = 32_768.0f
