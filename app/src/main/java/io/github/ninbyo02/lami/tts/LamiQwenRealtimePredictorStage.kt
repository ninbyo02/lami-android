package io.github.ninbyo02.lami.tts

import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import org.json.JSONObject

/** Explicit quantized full16 route; the existing exact BF16 voice keeps its own native library. */
internal class LamiQwenRealtimePredictorStage private constructor(
    model: File, manifest: JSONObject,
) : LamiQwenCodeStage {
    private val cosine = rotaryTable(manifest, "rope_cos")
    private val sine = rotaryTable(manifest, "rope_sin")
    private val projectionThreads = System.getProperty(THREADS_PROPERTY)?.let { value ->
        requireNotNull(value.toIntOrNull()) { "Invalid realtime predictor thread count: $value" }
            .also { require(it in 1..4) { "Realtime predictor threads must be in 1..4" } }
    } ?: 4
    private var handle = openNative(model.path.encodeToByteArray(), projectionThreads).also {
        check(it != 0L) { "Quantized Code Predictor initialization failed" }
    }
    private var parallelHeadVerified: Boolean? = null

    init {
        try { Log.i(TAG, "qwen_realtime_cp_open " + diagnostics()) }
        catch (failure: Throwable) {
            val old = handle
            handle = 0L
            runCatching { closeNative(old) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    @Synchronized
    override fun reset() = resetNative(openHandle())

    override suspend fun step(hidden: FloatArray, position: Int, checkActive: suspend () -> Unit): FloatArray =
        forward(hidden, position, true, checkActive)

    override suspend fun lastStep(hidden: FloatArray, position: Int, checkActive: suspend () -> Unit): FloatArray =
        forward(hidden, position, false, checkActive)

    private suspend fun forward(
        hidden: FloatArray, position: Int, retainCache: Boolean, checkActive: suspend () -> Unit,
    ): FloatArray {
        checkActive()
        val output = synchronized(this) {
            require(position in cosine.indices && hidden.size == 1024 && hidden.all(Float::isFinite))
            stepNative(openHandle(), hidden, cosine[position], sine[position], position, retainCache)
        }
        checkActive()
        require(output.size == 1024 && output.all(Float::isFinite))
        return output
    }

    @Synchronized
    fun scorePackedHead(weights: FloatBuffer, hidden: FloatArray): FloatArray? {
        if (parallelHeadVerified == false) return null
        val scores = scorePackedHeadNative(openHandle(), weights, hidden)
        if (parallelHeadVerified == null) {
            val serial = LamiVoiceMatrixKernels.logitsPacked4(weights, hidden, 2048)
            val matches = scores.size == serial.size && scores.indices.all {
                scores[it].toRawBits() == serial[it].toRawBits()
            }
            parallelHeadVerified = matches
            Log.i(TAG, "qwen_realtime_heads status=${if (matches) "verified" else "mismatch_serial"}")
            if (!matches) return serial
        }
        return scores
    }

    @Synchronized
    fun diagnostics(): String = JSONObject(diagnosticsNative(openHandle()))
        .put("projection_threads", projectionThreads).toString()

    @Synchronized
    override fun close() {
        if (handle == 0L) return
        val old = handle
        handle = 0L
        try { Log.i(TAG, "qwen_realtime_cp_close " + diagnosticsNative(old)) }
        finally { closeNative(old) }
    }

    private fun openHandle() = handle.also { check(it != 0L) { "Quantized Code Predictor is closed" } }
    private fun rotaryTable(manifest: JSONObject, name: String): List<FloatArray> {
        val rows = manifest.getJSONArray(name)
        return List(16) { row ->
            val values = rows.getJSONArray(row)
            FloatArray(128) { column -> values.getDouble(column).toFloat().also { require(it.isFinite()) } }
        }
    }

    private external fun openNative(path: ByteArray, threads: Int): Long
    private external fun resetNative(handle: Long)
    private external fun stepNative(
        handle: Long, input: FloatArray, rotaryCos: FloatArray, rotarySin: FloatArray,
        position: Int, retainCache: Boolean,
    ): FloatArray
    private external fun scorePackedHeadNative(handle: Long, weights: FloatBuffer, hidden: FloatArray): FloatArray
    private external fun diagnosticsNative(handle: Long): String
    private external fun closeNative(handle: Long)

    companion object {
        const val THREADS_PROPERTY = "lami.qwen.realtime.predictorThreads"
        private const val TAG = "LamiQwenTts"
        private val library by lazy { System.loadLibrary("lami_qwen_realtime_cp") }
        fun isAvailable(): Boolean = try { library; true } catch (_: LinkageError) { false }
        fun open(model: File, manifest: JSONObject): LamiQwenRealtimePredictorStage {
            library
            return LamiQwenRealtimePredictorStage(model, manifest)
        }
    }
}
