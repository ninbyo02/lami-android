package io.github.ninbyo02.lami.asr.platform.sherpa

import android.content.Context
import android.util.AtomicFile
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import io.github.ninbyo02.lami.asr.foundation.wake.JapaneseWakeWord
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordInputBatcher
import java.io.File
import java.security.MessageDigest
import kotlin.math.ceil
import org.json.JSONObject

/** Only the duration between phone timestamps is needed, since the native decoder may reset its time origin. */
internal data class JapaneseKeywordHit(val phoneDurationSamples: Int?, val bufferedAfterHitSamples: Int = 0)

/** The Apache-2.0 Japanese phone Zipformer runs through the app's existing sherpa-onnx JNI. */
internal class JapaneseKeywordSpotter(context: Context, phrase: JapaneseWakeWord) : AutoCloseable {
    private val spotter: KeywordSpotter
    private var stream: OnlineStream
    private val standbyBatcher: WakeWordInputBatcher?
    private var lastDecodeCount = 0
    val supportsStandbyBatching: Boolean get() = standbyBatcher != null
    var nativeInputCalls: Long = 0
        private set
    var nativeDecodeCalls: Long = 0
        private set

    init {
        val model = prepareWakeWordModel(context)
        // This pinned Zipformer model has a 32-feature-frame (320 ms) decode
        // stride. Calibrate against the native decoder before batching inputs.
        standbyBatcher = if (model.name == BATCHABLE_MODEL_REVISION) WakeWordInputBatcher(16) else null
        // A file-backed graph is specific to this configuration. The native constructor
        // reads it synchronously; no built-in or previously configured words remain active.
        val graph = File.createTempFile("wake-word-", ".txt", context.cacheDir)
        spotter = try {
            graph.writeText(phrase.keywordGraph())
            KeywordSpotter(config = KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = model.resolve(ENCODER).path,
                        decoder = model.resolve(DECODER).path,
                        joiner = model.resolve(JOINER).path,
                    ),
                    tokens = model.resolve(TOKENS).path,
                    numThreads = 1,
                    provider = "cpu",
                    modelType = "zipformer2",
                ),
                keywordsFile = graph.path,
                // Favor recall here. The independent ASR must still confirm the phrase.
                keywordsScore = 3.0f,
                keywordsThreshold = 0.20f,
                maxActivePaths = 8,
                numTrailingBlanks = 1,
            ))
        } finally {
            graph.delete()
        }
        stream = try {
            spotter.createStream().also { check(it.ptr != 0L) }
        } catch (failure: Throwable) {
            spotter.release()
            throw failure
        }
    }

    fun accept(samples: FloatArray): JapaneseKeywordHit? {
        check(standbyBatcher?.hasPendingAudio != true)
        return acceptWaveform(samples)
    }

    /** Lossless standby input; the native decoder still sees every sample in order. */
    fun acceptStandbyFrame(samples: FloatArray, quiet: Boolean = false): JapaneseKeywordHit? {
        val batcher = standbyBatcher ?: return accept(samples)
        val input = batcher.append(samples, quiet) ?: return null
        return try {
            val hit = acceptWaveform(input)
            val bufferedAfterHit = batcher.bufferedSamplesAfterHit(lastDecodeCount)
            batcher.onDecoded(lastDecodeCount)
            if (hit != null && bufferedAfterHit > 0) hit.copy(bufferedAfterHitSamples = bufferedAfterHit) else hit
        } finally {
            if (input !== samples) input.fill(0f)
        }
    }

    private fun acceptWaveform(samples: FloatArray): JapaneseKeywordHit? {
        lastDecodeCount = 0
        nativeInputCalls++
        stream.acceptWaveform(samples, 16_000)
        while (spotter.isReady(stream)) {
            spotter.decode(stream)
            lastDecodeCount++
            nativeDecodeCalls++
            val result = spotter.getResult(stream)
            if (result.keyword == "wake") {
                val times = result.timestamps
                val duration = if (times.isEmpty()) null else (times.last() - times.first())
                    .takeIf { it.isFinite() && it >= 0f }
                    ?.let { ceil(it * 16_000).toInt() }
                return JapaneseKeywordHit(duration)
            }
        }
        return null
    }

    fun reset() {
        // A microphone restart is a discontinuity. The native reset retains queued
        // feature frames, so use a fresh stream while keeping the loaded model.
        val replacement = spotter.createStream().also { check(it.ptr != 0L) }
        val previous = stream
        stream = replacement
        standbyBatcher?.reset()
        previous.release()
    }

    override fun close() {
        standbyBatcher?.close()
        try { stream.release() } finally { spotter.release() }
    }

    private companion object {
        const val ROOT = "wake_word"
        const val BATCHABLE_MODEL_REVISION = "3d616c79a6775e8d95432074d626d3232aaf09d1"
        const val ENCODER = "encoder-epoch-60-avg-1-chunk-16-left-64.onnx"
        const val DECODER = "decoder-epoch-60-avg-1-chunk-16-left-64.onnx"
        const val JOINER = "joiner-epoch-60-avg-1-chunk-16-left-64.onnx"
        const val TOKENS = "tokens.txt"

        fun prepareWakeWordModel(context: Context): File {
            val manifest = JSONObject(context.assets.open("$ROOT/manifest.json").bufferedReader().use { it.readText() })
            val revision = manifest.getString("revision")
            check(revision.matches(Regex("[0-9a-f]{40}")))
            val directory = context.noBackupFilesDir.resolve("$ROOT/$revision")
            check(directory.isDirectory || directory.mkdirs())
            val files = manifest.getJSONArray("files")
            val names = (0 until files.length()).map { files.getJSONObject(it).getString("name") }
            check(names.size == 4 && names.toSet() == setOf(ENCODER, DECODER, JOINER, TOKENS))
            for (index in names.indices) {
                val row = files.getJSONObject(index)
                val name = names[index]
                val expectedBytes = row.getLong("bytes")
                val expectedDigest = row.getString("sha256")
                val target = directory.resolve(name)
                if (target.isFile && target.length() == expectedBytes && sha256(target) == expectedDigest) continue
                val atomic = AtomicFile(target)
                val output = atomic.startWrite()
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    var total = 0L
                    context.assets.open("$ROOT/$name").use { source ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = source.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            total += count
                        }
                    }
                    check(total == expectedBytes && digest.digest().hex() == expectedDigest)
                    atomic.finishWrite(output)
                } catch (failure: Throwable) {
                    atomic.failWrite(output)
                    throw failure
                }
            }
            return directory
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { source ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().hex()
        }

        fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
    }
}
