package io.github.ninbyo02.lami.tts

import android.system.Os
import java.io.Closeable
import java.io.File
import java.security.MessageDigest

internal data class LamiQwenBenchmarkBackend(
    val id: String,
    val model: File? = null,
    val modelSha256: String? = null,
    val frames: Int? = null,
    val threads: Int = 2,
    val runtimeDirectory: File? = null,
    val backendLibrary: File? = null,
    val profilePrefix: File? = null,
    val htpHighPerformance: Boolean = false,
) {
    init {
        require(id in setOf("executorch-cpu", "ort-cpu", "ort-gpu", "ort-npu", "litert-cpu", "litert-gpu", "litert-npu"))
        require(frames == null || frames in 2..256)
        require(threads in 1..8)
        require(!htpHighPerformance || id == "litert-npu")
    }

    fun verify() {
        if (id == "executorch-cpu") return
        val path = requireNotNull(model)
        require(path.isFile && path.canonicalFile == path)
        val expected = requireNotNull(modelSha256)
        require(expected.matches(Regex("[0-9a-f]{64}")) && benchmarkFileSha256(path) == expected) {
            "Qwen benchmark model hash mismatch"
        }
    }

    fun open(runtime: LamiQwenAuditionRuntime): QwenBenchmarkPcmDecoder {
        val accelerator = id.substringAfter('-')
        return when {
            id == "executorch-cpu" -> QwenBenchmarkPcmDecoder("ExecuTorch CPU", null, null, runtime::decodeAudioCodes)
            id.startsWith("ort-") -> openOrt(accelerator)
            else -> {
                val count = requireNotNull(frames) { "LiteRT requires the exported frame capacity" }
                val decoder = LamiQwenLiteRtDecoder(requireNotNull(model), accelerator, runtimeDirectory, count,
                    threads = threads, highPerformance = htpHighPerformance)
                QwenBenchmarkPcmDecoder(decoder.hardwareEvidence, count, decoder, decoder::decode)
            }
        }
    }

    private fun openOrt(accelerator: String): QwenBenchmarkPcmDecoder {
        val dspDirectory = if (accelerator == "npu") runtimeDirectory else null
        val previousDspPath = dspDirectory?.let { Os.getenv("ADSP_LIBRARY_PATH") }
        val environment = Closeable {
            if (dspDirectory != null) {
                if (previousDspPath == null) Os.unsetenv("ADSP_LIBRARY_PATH")
                else Os.setenv("ADSP_LIBRARY_PATH", previousDspPath, true)
            }
        }
        var decoder: LamiQwenOrtDecoder? = null
        try {
            if (dspDirectory != null) Os.setenv("ADSP_LIBRARY_PATH", dspDirectory.absolutePath, true)
            val backend = backendLibrary ?: when (accelerator) {
                "gpu" -> runtimeDirectory?.resolve("libQnnGpu.so")
                "npu" -> runtimeDirectory?.resolve("libQnnHtp.so")
                else -> null
            }
            val opened = LamiQwenOrtDecoder(requireNotNull(model), threads, accelerator,
                runtimeDirectory?.resolve("liblami_onnxruntime_qnn.so"), backend, profilePrefix)
            decoder = opened
            val capacity = opened.frameCapacity
            require(frames == null || frames == capacity) { "ONNX model frame capacity differs from the benchmark" }
            return QwenBenchmarkPcmDecoder(opened.hardwareEvidence, capacity,
                Closeable { environment.use { opened.close() } }, opened::decode,
                if (profilePrefix == null) null else opened::endProfiling)
        } catch (failure: Throwable) {
            environment.use { decoder?.close() }
            throw failure
        }
    }
}

internal class QwenBenchmarkPcmDecoder(
    val hardwareEvidence: String,
    private val fixedFrames: Int?,
    private val native: Closeable?,
    private val run: (LongArray) -> FloatArray,
    private val endProfiling: (() -> String)? = null,
) : Closeable {
    fun decode(codes: LongArray): FloatArray {
        require(codes.size % 16 == 0)
        val frames = codes.size / 16
        require(frames in 2..256 && codes.all { it in 0L..2047L })
        val capacity = fixedFrames ?: frames
        require(frames <= capacity) { "Qwen decoder has $capacity frames, input has $frames frames" }
        val input = if (frames == capacity) codes else LongArray(16 * capacity).also { padded ->
            for (book in 0 until 16) codes.copyInto(padded, book * capacity, book * frames, (book + 1) * frames)
        }
        val samples = run(input)
        val samplesPerFrame = LamiQwenBundleContract.SAMPLES_PER_FRAME
        require(samples.size == capacity * samplesPerFrame)
        return (if (capacity == frames) samples else samples.copyOf(frames * samplesPerFrame)).also(LamiPcmContract::validate)
    }

    override fun close() { native?.close() }

    fun finishProfile(): String? = endProfiling?.invoke()
}

internal fun benchmarkFileSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1024 * 1024)
        while (true) {
            val size = input.read(buffer)
            if (size == -1) break
            digest.update(buffer, 0, size)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
