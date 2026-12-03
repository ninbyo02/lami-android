package io.github.ninbyo02.lami.tts

import java.io.File
import org.json.JSONObject

/** The separate ExecuTorch runtime with the exact BF16 weight operator, for instrumentation. */
internal class LamiQwenBf16DiagnosticStage(
    directory: File,
    manifest: JSONObject,
    threads: Int,
) : LamiQwenCodeStage {
    private val cosine = rotaryTable(manifest, "rope_cos")
    private val sine = rotaryTable(manifest, "rope_sin")
    private var handle: Long

    init {
        val library = directory.resolve("liblami_qwen_bf16_diagnostic.so")
        val model = directory.resolve(MODEL)
        require(library.isFile && library.canonicalFile == library && model.isFile && model.canonicalFile == model)
        System.load(library.path)
        handle = openNative(model.path.encodeToByteArray(), threads)
        check(handle != 0L) { "BF16 Code Predictor initialization failed" }
    }

    @Synchronized
    override fun reset() = resetNative(openHandle())

    override suspend fun step(hidden: FloatArray, position: Int, checkActive: suspend () -> Unit): FloatArray =
        forward(hidden, position, retainCache = true, checkActive)

    override suspend fun lastStep(hidden: FloatArray, position: Int, checkActive: suspend () -> Unit): FloatArray =
        forward(hidden, position, retainCache = false, checkActive)

    private suspend fun forward(
        hidden: FloatArray,
        position: Int,
        retainCache: Boolean,
        checkActive: suspend () -> Unit,
    ): FloatArray {
        checkActive()
        val output = synchronized(this) {
            require(position in cosine.indices && hidden.size == 1024)
            stepNative(openHandle(), hidden, cosine[position], sine[position], position, retainCache)
        }
        checkActive()
        require(output.size == 1024 && output.all(Float::isFinite))
        return output
    }

    @Synchronized
    override fun close() {
        if (handle == 0L) return
        closeNative(handle)
        handle = 0L
    }

    private fun openHandle() = handle.also { check(it != 0L) { "BF16 comparator is closed" } }

    private fun rotaryTable(manifest: JSONObject, name: String): List<FloatArray> {
        val rows = manifest.getJSONArray(name)
        return List(16) { row -> FloatArray(128) { column -> rows.getJSONArray(row).getDouble(column).toFloat() } }
    }

    private external fun openNative(path: ByteArray, threads: Int): Long
    private external fun resetNative(handle: Long)
    private external fun stepNative(
        handle: Long, input: FloatArray, rotaryCos: FloatArray, rotarySin: FloatArray, position: Int, retainCache: Boolean,
    ): FloatArray
    private external fun closeNative(handle: Long)

    companion object {
        const val DIRECTORY = "diagnostics/qwen-runtime/bf16-predictor"
        const val MODEL = "cp-bf16-storage-fp32.pte"
        const val MODEL_SHA256 = "150c7d9da98596acc4e6c8d90cb81e89c8a9a44c9093b4b3eb692aa8697c015c"
    }
}
