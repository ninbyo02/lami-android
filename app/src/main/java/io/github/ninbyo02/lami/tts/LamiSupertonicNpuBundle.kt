package io.github.ninbyo02.lami.tts

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** The two validated QAIRT contexts for the Light5 denoiser on SM8750. */
internal class LamiSupertonicNpuBundle private constructor(
    val directory: File,
    val nativeDirectory: File,
    private val estimator: File,
) {
    suspend fun verify() {
        val context = currentCoroutineContext()
        val buffer = ByteArray(1024 * 1024)
        val files = buckets.associate { directory.resolve(it.file) to it.sha256 } + (estimator to ESTIMATOR_SHA256)
        val dates = files.keys.associateWith { it.lastModified() }
        for ((file, expected) in files) {
            val digest = MessageDigest.getInstance("SHA-256")
            require(file.canonicalFile == file && file.isFile) { "Supertonic のファイルが見つかりません。" }
            file.inputStream().use { input ->
                while (true) {
                    context.ensureActive()
                    val size = input.read(buffer)
                    if (size < 0) break
                    digest.update(buffer, 0, size)
                }
            }
            require(digest.digest().toHexString() == expected) { "Supertonic の NPU データが一致しません。" }
        }
        require(dates.all { (file, date) -> file.lastModified() == date }) {
            "検証中に Supertonic のデータが変更されました。"
        }
    }

    companion object {
        const val MODEL_ID = "supertonic3:light5-npu"
        const val CPU_MODEL_ID = "supertonic3-light5"
        const val RELATIVE_DIRECTORY = "local_models/tts_acceleration/supertonic3/light5-npu"
        const val SOC = "SM8750"
        private const val CONTEXT_QAIRT = "2.44.0.260225"
        private const val ESTIMATOR_SHA256 = "20cd86fa5c6effedfda0e7cffe5b0569ca401c440a0c3a1d72bf39286c0db3fd"
        private val requiredLibraries = listOf(
            "libQnnHtp.so", "libQnnSystem.so", "libQnnHtpV79Stub.so", "libQnnHtpV79Skel.so",
        )

        private data class Bucket(
            val textTokens: Int, val latentFrames: Int, val file: String, val bytes: Long, val sha256: String,
        )

        private val buckets = listOf(
            Bucket(32, 64, "ve-edge-t32-l64.bin", 133_033_984,
                "96a4039b75bb1059557a4be6abc823f08a43a71a35e53c196abda07b24ca5d0a"),
            Bucket(64, 128, "ve-edge-t64-l128.bin", 137_027_584,
                "86facb118fb3b5ccf5cbd656ba3e72a3b53e80ece52425d014309fb4ab3b9bdd"),
        )

        fun hasRuntimeLibraries(nativeDirectory: File): Boolean =
            requiredLibraries.all { nativeDirectory.resolve(it).isFile }

        fun read(directory: File, nativeDirectory: File, estimator: File): LamiSupertonicNpuBundle {
            require(directory.canonicalFile == directory && directory.isDirectory) { "invalid_context_directory" }
            require(hasRuntimeLibraries(nativeDirectory)) { "missing_qairt_libraries" }
            val manifest = directory.resolve("manifest.json")
            require(manifest.canonicalFile == manifest && manifest.isFile && manifest.length() in 1..16_384) {
                "invalid_context_manifest"
            }
            val data = JSONObject(manifest.readText())
            require(data.getInt("version") == 1 && data.getString("backend") == "qnn-htp" &&
                data.getString("soc") == SOC && data.getString("qairtVersion") == CONTEXT_QAIRT &&
                data.getString("vectorEstimatorSha256") == ESTIMATOR_SHA256) { "incompatible_context_manifest" }
            val entries = data.getJSONArray("buckets")
            require(entries.length() == buckets.size) { "invalid_context_count" }
            for ((index, bucket) in buckets.withIndex()) {
                val entry = entries.getJSONObject(index)
                require(entry.getInt("textTokens") == bucket.textTokens && entry.getInt("latentFrames") == bucket.latentFrames &&
                    entry.getString("file") == bucket.file && entry.getLong("bytes") == bucket.bytes &&
                    entry.getString("sha256") == bucket.sha256) { "incompatible_context_entry_${bucket.file}" }
                val file = directory.resolve(bucket.file)
                require(file.canonicalFile == file && file.isFile && file.length() == bucket.bytes) {
                    "invalid_context_file_${bucket.file}"
                }
            }
            return LamiSupertonicNpuBundle(directory, nativeDirectory, estimator)
        }
    }
}
