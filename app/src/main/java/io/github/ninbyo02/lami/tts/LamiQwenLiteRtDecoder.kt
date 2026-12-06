package io.github.ninbyo02.lami.tts

import java.io.Closeable
import java.io.File

/** Runs one fixed-size waveform window on a single requested LiteRT accelerator. */
internal class LamiQwenLiteRtDecoder(
    model: File,
    accelerator: String,
    runtimeDirectory: File?,
    private val frames: Int,
    threads: Int = 2,
    highPerformance: Boolean = false,
    requireFullGpuDelegation: Boolean = false,
) : Closeable {
    private var handle: Long
    val hardwareEvidence: String

    init {
        val hardware = when (accelerator.lowercase()) {
            "cpu" -> 1
            "gpu" -> 2
            "npu" -> 4
            else -> throw IllegalArgumentException("Expected a LiteRT CPU, GPU or NPU accelerator")
        }
        require(model.isFile && frames in 2..256 && threads > 0)
        require(runtimeDirectory == null || runtimeDirectory.resolve("libLiteRt.so").isFile)
        require(!highPerformance || hardware == 4) { "HTP performance mode requires LiteRT NPU" }
        require(!requireFullGpuDelegation || hardware == 2 && runtimeDirectory != null) {
            "Strict GPU delegation requires a local LiteRT GPU runtime"
        }
        handle = openNative(
            model.absolutePath.toByteArray(Charsets.UTF_8),
            runtimeDirectory?.absolutePath.orEmpty().toByteArray(Charsets.UTF_8),
            hardware,
            frames,
            threads,
            highPerformance,
            requireFullGpuDelegation,
        )
        check(handle != 0L) { "LiteRT waveform decoder failed to open" }
        hardwareEvidence = try {
            hardwareEvidenceNative(handle)
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    @Synchronized
    fun decode(codes: LongArray): FloatArray {
        check(handle != 0L) { "LiteRT waveform decoder is closed" }
        return runNative(handle, codes)
    }

    /** Pads each codebook to the export size and returns only the input's PCM frames. */
    fun decodeWindow(codes: LongArray): FloatArray {
        require(codes.size % CODEBOOKS == 0)
        val inputFrames = codes.size / CODEBOOKS
        require(inputFrames in 2..frames)
        val input = if (inputFrames == frames) codes else LongArray(CODEBOOKS * frames).also { padded ->
            for (book in 0 until CODEBOOKS) {
                val start = book * inputFrames
                codes.copyInto(padded, book * frames, start, start + inputFrames)
            }
        }
        val samplesPerFrame = LamiQwenBundleContract.SAMPLES_PER_FRAME
        val pcm = decode(input)
        require(pcm.size == frames * samplesPerFrame)
        return (if (inputFrames == frames) pcm else pcm.copyOf(inputFrames * samplesPerFrame))
            .also(LamiPcmContract::validate)
    }

    @Synchronized
    override fun close() {
        if (handle == 0L) return
        closeNative(handle)
        handle = 0L
    }

    private external fun openNative(
        model: ByteArray,
        runtimeDirectory: ByteArray,
        hardware: Int,
        frames: Int,
        threads: Int,
        highPerformance: Boolean,
        requireFullGpuDelegation: Boolean,
    ): Long
    private external fun hardwareEvidenceNative(handle: Long): String
    private external fun runNative(handle: Long, codes: LongArray): FloatArray
    private external fun closeNative(handle: Long)

    private companion object {
        const val CODEBOOKS = 16
        init { System.loadLibrary("lami_qwen_litert_decoder") }
    }
}
