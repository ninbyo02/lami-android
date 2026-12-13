package io.github.ninbyo02.lami.tts

import android.os.Build
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal interface LamiGpuExperimentSession {
    val gpuPreparationState: Int
    suspend fun refreshGpuPreparation()
    suspend fun releaseGpuMemory()
}

/** Pinned FP32 bundle for the NX733J. */
internal class LamiSupertonicGpuBundle private constructor(val directory: File) {
    val estimator: File get() = directory.resolve("vector_estimator.fp32.onnx")
    val vocoder: File get() = directory.resolve("vocoder.fp32.onnx")

    suspend fun verify() {
        val context = currentCoroutineContext()
        val dates = files.keys.associateWith { directory.resolve(it).lastModified() }
        val buffer = ByteArray(1024 * 1024)
        for ((name, expected) in files) {
            val file = directory.resolve(name)
            require(file.canonicalFile == file && file.isFile) { "invalid_gpu_file_$name" }
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                while (true) {
                    context.ensureActive()
                    val size = input.read(buffer)
                    if (size < 0) break
                    hash.update(buffer, 0, size)
                }
            }
            require(hash.digest().toHexString() == expected) { "gpu_hash_mismatch_$name" }
        }
        require(dates.all { (name, time) -> directory.resolve(name).lastModified() == time }) { "gpu_bundle_changed" }
    }

    companion object {
        const val MODEL_ID = "supertonic3:light5-gpu-fp32"
        const val RELATIVE_DIRECTORY = "local_models/tts_acceleration/supertonic3/light5-gpu-fp32"
        fun supportedDevice(): Boolean = Build.MODEL.equals("NX733J", true) &&
            Build.SOC_MODEL.equals("SM8750", true) && LamiSupertonicStreamingRuntime.gpuAvailable

        private val files = mapOf(
            "vector_estimator.tflite" to "c495f5c8752f50e5f295c187836dc733877cb5f9848040bb93877150820a9b4e",
            "vocoder.tflite" to "be266c8f7ea3d6b6d202d4a365748aeaa8a837016fff60146bbbc906f3201632",
            "vector_estimator.fp32.onnx" to "883ac868ea0275ef0e991524dc64f16b3c0376efd7c320af6b53f5b780d7c61c",
            "vocoder.fp32.onnx" to "085de76dd8e8d5836d6ca66826601f615939218f90e519f70ee8a36ed2a4c4ba",
            "runtime/libLiteRt.so" to "e5b7e3413a8b428b1a1b669f368cf613058868bc7b63e10d0b9c2e6ba55c97d8",
            "runtime/libLiteRtClGlAccelerator.so" to "c200369269a3994b646a8d0ac56ff29127c6ce742abcfd345a7d478eab3b6c6d",
        )
        fun read(directory: File): LamiSupertonicGpuBundle {
            require(directory.canonicalFile == directory && directory.isDirectory) { "missing_gpu_directory" }
            val manifest = directory.resolve("manifest.json")
            require(manifest.canonicalFile == manifest && manifest.isFile && manifest.length() in 1..16_384) { "invalid_gpu_manifest" }
            val data = JSONObject(manifest.readText())
            require(data.getInt("schema") == 1 && data.getString("kind") == "supertonic3-light5-gpu-fp32" &&
                data.getString("soc") == "SM8750" && data.getString("device") == "NX733J" && data.getString("precision") == "fp32" &&
                data.getInt("maxTextTokens") == 64 && data.getInt("maxLatentFrames") == 128 && data.getInt("vocoderFrames") == 64 &&
                data.getInt("leftContext") == 24 && data.getInt("sampleRate") == 44100 && data.getInt("samplesPerFrame") == 3072) {
                "incompatible_gpu_manifest"
            }
            val entries = data.getJSONArray("files")
            require(entries.length() == files.size) { "invalid_gpu_file_count" }
            val seen = mutableSetOf<String>()
            for (index in 0 until entries.length()) {
                val entry = entries.getJSONObject(index)
                val name = entry.getString("file")
                require(seen.add(name) && files[name] == entry.getString("sha256")) { "incompatible_gpu_file" }
                val file = directory.resolve(name)
                require(file.canonicalFile == file && file.isFile && file.length() == entry.getLong("bytes")) { "invalid_gpu_file_$name" }
            }
            return LamiSupertonicGpuBundle(directory)
        }
    }
}
