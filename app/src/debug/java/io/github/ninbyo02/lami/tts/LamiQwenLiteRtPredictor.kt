package io.github.ninbyo02.lami.tts

import java.io.Closeable
import java.io.File

/** Runs the diagnostic predictor with GPU buffers retained across codec steps. */
internal class LamiQwenLiteRtPredictor(
    model: File,
    runtimeDirectory: File,
    useFp16: Boolean = false,
) : Closeable {
    private var handle: Long
    val hardwareEvidence: String

    init {
        require(model.isFile && runtimeDirectory.resolve("libLiteRt.so").isFile)
        handle = openNative(model.absolutePath.encodeToByteArray(), runtimeDirectory.absolutePath.encodeToByteArray(), useFp16)
        check(handle != 0L) { "LiteRT Code Predictor failed to open" }
        hardwareEvidence = try {
            hardwareEvidenceNative(handle)
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    @Synchronized
    fun reset() = resetNative(openHandle())

    @Synchronized
    fun step(embedding: FloatArray, cosine: FloatArray, sine: FloatArray, position: Int): FloatArray =
        stepNative(openHandle(), embedding, cosine, sine, position)

    @Synchronized
    override fun close() {
        if (handle == 0L) return
        closeNative(handle)
        handle = 0L
    }

    private fun openHandle(): Long = handle.also { check(it != 0L) { "LiteRT Code Predictor is closed" } }

    private external fun openNative(model: ByteArray, runtimeDirectory: ByteArray, useFp16: Boolean): Long
    private external fun hardwareEvidenceNative(handle: Long): String
    private external fun resetNative(handle: Long)
    private external fun stepNative(
        handle: Long,
        embedding: FloatArray,
        cosine: FloatArray,
        sine: FloatArray,
        position: Int,
    ): FloatArray
    private external fun closeNative(handle: Long)

    private companion object {
        init { System.loadLibrary("lami_qwen_litert_decoder") }
    }
}
