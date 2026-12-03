package io.github.ninbyo02.lami.tts

import android.os.Build
import android.os.Process
import android.util.Log
import io.github.ninbyo02.lami.BuildConfig
import java.io.File
import java.nio.FloatBuffer
import org.json.JSONObject

/** Keeps the original BF16 weight bits and runs the projection arithmetic in FP32. */
internal class LamiQwenBf16Stage private constructor(model: File, manifest: JSONObject) : LamiQwenCodeStage {
    private val cosine = rotaryTable(manifest, "rope_cos")
    private val sine = rotaryTable(manifest, "rope_sin")
    private var handle = openNative(model.path.encodeToByteArray(), PREDICTOR_THREADS).also {
        check(it != 0L) { "BF16 Code Predictor initialization failed" }
    }
    private var parallelHeadVerified: Boolean? = null

    init {
        if (BuildConfig.DEBUG && Log.isLoggable("LamiQwenPairedBody", Log.DEBUG)) {
            val status = try {
                enablePairedBodyNative(handle)
                "enabled"
            } catch (_: UnsatisfiedLinkError) {
                "legacy_single_tile"
            }
            Log.i(TAG, "qwen_paired_body status=$status")
        }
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
            require(position in cosine.indices && hidden.size == HIDDEN_WIDTH)
            stepNative(openHandle(), hidden, cosine[position], sine[position], position, retainCache)
        }
        checkActive()
        require(output.size == HIDDEN_WIDTH && output.all(Float::isFinite))
        return output
    }

    @Synchronized
    fun scorePackedHead(weights: FloatBuffer, hidden: FloatArray): FloatArray? {
        if (parallelHeadVerified == false) return null
        val scores = try {
            scorePackedHeadNative(openHandle(), weights, hidden)
        } catch (_: UnsatisfiedLinkError) {
            parallelHeadVerified = false
            Log.i(TAG, "qwen_parallel_heads status=legacy_serial")
            return null
        }
        if (parallelHeadVerified == null) {
            val serial = LamiVoiceMatrixKernels.logitsPacked4(weights, hidden, HEAD_ROWS)
            val matches = scores.size == serial.size && scores.indices.all { scores[it].toRawBits() == serial[it].toRawBits() }
            parallelHeadVerified = matches
            Log.i(TAG, "qwen_parallel_heads status=${if (matches) "verified" else "mismatch_serial"}")
            if (!matches) return serial
        }
        return scores
    }

    @Synchronized
    override fun close() {
        if (handle == 0L) return
        closeNative(handle)
        handle = 0L
    }

    private fun openHandle() = handle.also { check(it != 0L) { "BF16 Code Predictor is closed" } }

    private fun rotaryTable(manifest: JSONObject, name: String): List<FloatArray> {
        val rows = manifest.getJSONArray(name)
        return List(LamiQwenGpuBundle.PREDICTOR_CAPACITY) { row ->
            val values = rows.getJSONArray(row)
            FloatArray(128) { column -> values.getDouble(column).toFloat() }
        }
    }

    private external fun openNative(path: ByteArray, threads: Int): Long
    private external fun resetNative(handle: Long)
    private external fun stepNative(
        handle: Long, input: FloatArray, rotaryCos: FloatArray, rotarySin: FloatArray, position: Int, retainCache: Boolean,
    ): FloatArray
    private external fun scorePackedHeadNative(handle: Long, weights: FloatBuffer, hidden: FloatArray): FloatArray
    private external fun enablePairedBodyNative(handle: Long)
    private external fun closeNative(handle: Long)

    companion object {
        private const val PREDICTOR_THREADS = 4
        private const val HIDDEN_WIDTH = 1024
        private const val HEAD_ROWS = 2048
        private const val TAG = "LamiQwenTts"
        private val library by lazy { System.loadLibrary("lami_qwen_bf16") }

        fun open(model: File, manifest: JSONObject): LamiQwenBf16Stage {
            check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_64_BIT_ABIS &&
                Build.SOC_MODEL.equals("SM8750", ignoreCase = true)) { "BF16 Code Predictor requires SM8750 arm64" }
            library
            return LamiQwenBf16Stage(model, manifest)
        }
    }
}
