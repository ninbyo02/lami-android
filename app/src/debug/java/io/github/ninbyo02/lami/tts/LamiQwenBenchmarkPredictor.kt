package io.github.ninbyo02.lami.tts

import java.io.File
import org.json.JSONObject

internal data class LamiQwenBenchmarkPredictor(
    val model: File,
    val sha256: String,
    val runtimeDirectory: File,
) {
    fun verify() {
        require(model.isFile && sha256.matches(Regex("[0-9a-f]{64}")) && benchmarkFileSha256(model) == sha256) {
            "Qwen Code Predictor benchmark model hash mismatch"
        }
        require(runtimeDirectory.resolve("libLiteRt.so").isFile)
    }

    fun open(manifest: JSONObject): Session {
        val cosine = rotary(manifest, "rope_cos")
        val sine = rotary(manifest, "rope_sin")
        return Session(LamiQwenLiteRtPredictor(model, runtimeDirectory), cosine, sine)
    }

    private fun rotary(manifest: JSONObject, name: String): List<FloatArray> {
        val positions = manifest.getJSONArray(name)
        return List(LamiQwenBundleContract.CP_CAPACITY) { position ->
            val row = positions.getJSONArray(position)
            FloatArray(128) { row.getDouble(it).toFloat() }
        }
    }

    internal class Session(
        private val native: LamiQwenLiteRtPredictor,
        private val cosine: List<FloatArray>,
        private val sine: List<FloatArray>,
    ) : LamiQwenCodeStage {
        val hardwareEvidence = native.hardwareEvidence

        override fun reset() = native.reset()

        override suspend fun step(hidden: FloatArray, position: Int, checkActive: suspend () -> Unit): FloatArray {
            checkActive()
            val next = native.step(hidden, cosine[position], sine[position], position)
            checkActive()
            require(next.size == 1024 && next.all(Float::isFinite))
            return next
        }

        override fun close() = native.close()
    }
}
