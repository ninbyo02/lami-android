package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.BuildConfig
import java.io.File
import org.json.JSONObject

/** Two independent Code Predictor lanes advanced at the same codebook position. */
internal class LamiQwenBf16PairStage private constructor(model: File, manifest: JSONObject) : AutoCloseable {
    private val cosine = rotaryTable(manifest, "rope_cos")
    private val sine = rotaryTable(manifest, "rope_sin")
    private var handle = openNative(model.path.encodeToByteArray(), THREADS).also {
        check(it != 0L) { "Independent BF16 Code Predictor initialization failed" }
    }

    @Synchronized
    fun reset() = resetNative(openHandle())

    suspend fun step(hidden: List<FloatArray>, position: Int, checkActive: suspend () -> Unit): List<FloatArray> =
        forward(hidden, position, retainCache = true, checkActive)

    suspend fun lastStep(hidden: List<FloatArray>, position: Int, checkActive: suspend () -> Unit): List<FloatArray> =
        forward(hidden, position, retainCache = false, checkActive)

    private suspend fun forward(
        hidden: List<FloatArray>, position: Int, retainCache: Boolean, checkActive: suspend () -> Unit,
    ): List<FloatArray> {
        require(hidden.size == 2 && hidden.all { it.size == HIDDEN_WIDTH } && position in cosine.indices)
        checkActive()
        val rows = synchronized(this) {
            stepNative(openHandle(), hidden[0], hidden[1], cosine[position], sine[position], position, retainCache)
        }
        checkActive()
        require(rows.size == 2 * HIDDEN_WIDTH && rows.all(Float::isFinite))
        return listOf(rows.copyOfRange(0, HIDDEN_WIDTH), rows.copyOfRange(HIDDEN_WIDTH, rows.size))
    }

    @Synchronized
    override fun close() {
        if (handle == 0L) return
        closeNative(handle)
        handle = 0L
    }

    private fun openHandle() = handle.also { check(it != 0L) { "Independent BF16 Code Predictor is closed" } }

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
        handle: Long, first: FloatArray, second: FloatArray, cosine: FloatArray, sine: FloatArray,
        position: Int, retainCache: Boolean,
    ): FloatArray
    private external fun closeNative(handle: Long)

    companion object {
        private const val THREADS = 4
        private const val HIDDEN_WIDTH = 1024

        /** The ordinary BF16 stage registers these optional JNI methods when it opens. */
        fun open(model: File, manifest: JSONObject): LamiQwenBf16PairStage {
            check(BuildConfig.DEBUG)
            return LamiQwenBf16PairStage(model, manifest)
        }
    }
}
