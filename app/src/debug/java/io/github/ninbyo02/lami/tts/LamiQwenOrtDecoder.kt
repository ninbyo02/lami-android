package io.github.ninbyo02.lami.tts

import java.io.Closeable
import java.io.File

/** Test-only Qwen waveform decoder with explicitly selected ONNX Runtime providers. */
internal class LamiQwenOrtDecoder(
    model: File,
    threads: Int,
    backend: String = "cpu",
    runtimeLibrary: File? = null,
    backendLibrary: File? = null,
    profilePrefix: File? = null,
) : Closeable {
    private var handle = openNative(
        model.absolutePath.encodeToByteArray(),
        threads,
        backend.encodeToByteArray(),
        (runtimeLibrary?.absolutePath ?: if (backend == "cpu") "libonnxruntime.so" else "liblami_onnxruntime_qnn.so")
            .encodeToByteArray(),
        (backendLibrary?.absolutePath ?: when (backend) {
            "gpu" -> "libQnnGpu.so"
            "npu" -> "libQnnHtp.so"
            else -> ""
        }).encodeToByteArray(),
        profilePrefix?.absolutePath?.encodeToByteArray(),
    )

    val frameCapacity: Int? get() = frameCapacityNative(handle).takeIf { it != 0 }
    val hardwareEvidence: String get() = hardwareEvidenceNative(handle)

    fun decode(codes: LongArray): FloatArray = runNative(handle, codes).also(LamiPcmContract::validate)

    fun endProfiling(): String = endProfilingNative(handle)

    override fun close() {
        closeNative(handle)
        handle = 0
    }

    private external fun openNative(
        model: ByteArray,
        threads: Int,
        backend: ByteArray,
        runtimeLibrary: ByteArray,
        backendLibrary: ByteArray,
        profilePrefix: ByteArray?,
    ): Long
    private external fun frameCapacityNative(handle: Long): Int
    private external fun hardwareEvidenceNative(handle: Long): String
    private external fun endProfilingNative(handle: Long): String
    private external fun runNative(handle: Long, codes: LongArray): FloatArray
    private external fun closeNative(handle: Long)

    private companion object {
        init { System.loadLibrary("lami_qwen_ort_decoder") }
    }
}
