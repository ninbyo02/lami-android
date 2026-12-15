package io.github.ninbyo02.lami.models

import java.io.File
import org.json.JSONObject

/** Fixed, reviewed model bundles. A selected file never supplies its own trusted hashes. */
enum class PublicModelBundle(
    val id: String,
    val label: String,
    val detail: String,
    val relativeDirectory: String,
) {
    LIGHT5(
        "supertonic3-light5", "Light5（CPU）",
        "日本語の端末内音声合成。対応する配布版のモデルと音声、計7ファイルが必要です。",
        "local_models/tts_audition/supertonic3/light5",
    ),
    LIGHT5_GPU(
        "supertonic3-light5-gpu-fp32", "Light5 GPU 追加データ",
        "Light5（CPU）に追加します。現在の対応端末は NX733J / SM8750。対応する GPU ランタイムも必要です。",
        "local_models/tts_acceleration/supertonic3/light5-gpu-fp32",
    ),
    LIGHT5_NPU(
        "supertonic3-light5-npu", "Light5 NPU 追加データ",
        "Light5（CPU）に追加します。SM8750 と、QAIRT 2.44.0 対応のアプリが必要です。",
        "local_models/tts_acceleration/supertonic3/light5-npu",
    ),
    LAYA_SM8750(
        "laya-sm8750", "Laya（SM8750・開発版）",
        "意図分類モデル3ファイルのみ。開発版アプリ向けです。QAIRT 2.50.40 ランタイムと既存の開発用設定が別途必要です。",
        "laya",
    );

    /** Model payload only; importing also needs a small amount of working space. */
    val totalBytes: Long? get() = PublicModelCatalog.recipe(this).totalBytes
}

data class PublicModelImportStatus(val installed: Boolean, val blockedReason: String?)

data class PublicModelImportProgress(
    val phase: String,
    val copiedBytes: Long,
    val totalBytes: Long,
    val currentFile: String? = null,
)

data class PublicModelImportResult(val bundle: PublicModelBundle, val directory: File)

internal data class PublicModelFile(
    val name: String,
    val bytes: Long?,
    val sha256: String,
    val destination: String = name,
    val maximumBytes: Long = bytes ?: 512L * 1024 * 1024,
)

internal data class PublicModelRecipe(
    val id: String,
    val relativeDirectory: String,
    val files: List<PublicModelFile>,
    val legacyDirectories: List<String> = emptyList(),
    val generatedFiles: (Map<String, Long>) -> Map<String, ByteArray> = { emptyMap() },
    val validLayout: (File) -> Boolean = { true },
) {
    val totalBytes: Long? get() = if (files.all { it.bytes != null }) files.sumOf { it.bytes!! } else null
    val maximumBytes: Long get() = files.sumOf { it.maximumBytes }
}

/** Pins mirror distribution/huggingface/catalog.json and the existing GPU/NPU runtime contracts. */
internal object PublicModelCatalog {
    private const val ESTIMATOR_SHA = "20cd86fa5c6effedfda0e7cffe5b0569ca401c440a0c3a1d72bf39286c0db3fd"
    private const val LAYA_MODEL_DIRECTORY = "qairt-2.50.40.260831"

    private val cpuFiles = listOf(
        PublicModelFile("duration_predictor.int8.onnx", 3_700_147, "c3eb91414d5ff8a7a239b7fe9e34e7e2bf8a8140d8375ffb14718b1c639325db"),
        PublicModelFile("text_encoder.int8.onnx", 36_416_150, "c7befd5ea8c3119769e8a6c1486c4edc6a3bc8365c67621c881bbb774b9902ff"),
        PublicModelFile("tts.json", 8_253, "42078d3aef1cd43ab43021f3c54f47d2d75ceb4e75f627f118890128b06a0d09"),
        PublicModelFile("unicode_indexer.bin", 262_144, "8402ca48e5189a8950138580b0fff64db6f072f24ac07cd54ba8b2fbb9883b30"),
        PublicModelFile("vector_estimator.int8.onnx", 78_400_833, ESTIMATOR_SHA),
        PublicModelFile("vocoder.int8.onnx", 25_991_073, "e923d60f53f95eb1ce235f1dc33ec56d9c057823c96fa6f8acf98f32b0da6152"),
        PublicModelFile("voice.bin", 517_168, "45caed700f66663368ee21a6ca3f93e98d5d1461a397596004e40930ca9aa159"),
    )
    private val gpuFiles = listOf(
        PublicModelFile("vector_estimator.tflite", 256_155_060, "c495f5c8752f50e5f295c187836dc733877cb5f9848040bb93877150820a9b4e"),
        PublicModelFile("vocoder.tflite", 101_520_448, "be266c8f7ea3d6b6d202d4a365748aeaa8a837016fff60146bbbc906f3201632"),
        PublicModelFile("vector_estimator.fp32.onnx", 256_534_781, "883ac868ea0275ef0e991524dc64f16b3c0376efd7c320af6b53f5b780d7c61c"),
        PublicModelFile("vocoder.fp32.onnx", 101_424_195, "085de76dd8e8d5836d6ca66826601f615939218f90e519f70ee8a36ed2a4c4ba"),
        PublicModelFile("runtime/libLiteRt.so", 5_629_696, "e5b7e3413a8b428b1a1b669f368cf613058868bc7b63e10d0b9c2e6ba55c97d8"),
        PublicModelFile("runtime/libLiteRtClGlAccelerator.so", 3_253_032, "c200369269a3994b646a8d0ac56ff29127c6ce742abcfd345a7d478eab3b6c6d"),
    )
    private val npuFiles = listOf(
        PublicModelFile("ve-edge-t32-l64.bin", 133_033_984, "96a4039b75bb1059557a4be6abc823f08a43a71a35e53c196abda07b24ca5d0a"),
        PublicModelFile("ve-edge-t64-l128.bin", 137_027_584, "86facb118fb3b5ccf5cbd656ba3e72a3b53e80ece52425d014309fb4ab3b9bdd"),
    )
    private val layaFiles = listOf(
        PublicModelFile("router.bin", 525_954_968, "ae4b461b9d785a27884954a6eecaf218507450ba74141fbeb269284475046dc9", "$LAYA_MODEL_DIRECTORY/router.bin"),
        PublicModelFile("context-info.json", 10_175, "177e6007099a31c71c9c326dd0496ad63ed4bbbe5d03556a2e5a9baef9000e87", "$LAYA_MODEL_DIRECTORY/context-info.json"),
        PublicModelFile("tokenizer.json", 3_583_228, "6c8aaa9a542084f2457eab775d4eeb51f92a70c0fd9de28d5edb0ddec3c08d30"),
    )

    fun recipe(bundle: PublicModelBundle): PublicModelRecipe = when (bundle) {
        PublicModelBundle.LIGHT5 -> PublicModelRecipe(
            bundle.id, bundle.relativeDirectory, cpuFiles,
            legacyDirectories = listOf("supertonic3-light5"),
            generatedFiles = { manifest("""{"profile":"light5","recommended_runtime_options":{"steps":5,"sid":0}}""") },
            validLayout = { directory -> validCpuManifest(directory) },
        )
        PublicModelBundle.LIGHT5_GPU -> PublicModelRecipe(
            bundle.id, bundle.relativeDirectory, gpuFiles,
            generatedFiles = { sizes -> manifest(gpuManifest(sizes)) },
            validLayout = { directory -> validGpuManifest(directory) },
        )
        PublicModelBundle.LIGHT5_NPU -> PublicModelRecipe(
            bundle.id, bundle.relativeDirectory, npuFiles,
            generatedFiles = { manifest(npuManifest()) },
            validLayout = { directory -> validNpuManifest(directory) },
        )
        PublicModelBundle.LAYA_SM8750 -> PublicModelRecipe(bundle.id, bundle.relativeDirectory, layaFiles)
    }

    private fun manifest(text: String) = mapOf("manifest.json" to text.toByteArray(Charsets.UTF_8))

    private fun gpuManifest(sizes: Map<String, Long>): String = """{
        "schema":1,"kind":"supertonic3-light5-gpu-fp32","soc":"SM8750","device":"NX733J","precision":"fp32",
        "maxTextTokens":64,"maxLatentFrames":128,"vocoderFrames":64,"leftContext":24,"sampleRate":44100,"samplesPerFrame":3072,
        "files":[${gpuFiles.joinToString(",") { """{"file":"${it.name}","bytes":${sizes.getValue(it.name)},"sha256":"${it.sha256}"}""" }}]
    }""".trimIndent()

    private fun npuManifest(): String = """{
        "version":1,"backend":"qnn-htp","soc":"SM8750","qairtVersion":"2.44.0.260225","vectorEstimatorSha256":"$ESTIMATOR_SHA",
        "buckets":[${npuFiles.mapIndexed { index, file ->
            """{"textTokens":${if (index == 0) 32 else 64},"latentFrames":${if (index == 0) 64 else 128},"file":"${file.name}","bytes":${file.bytes},"sha256":"${file.sha256}"}"""
        }.joinToString(",")}]
    }""".trimIndent()

    private fun readManifest(directory: File): JSONObject? = runCatching {
        val file = directory.resolve("manifest.json")
        require(file.canonicalFile == file && file.isFile && file.length() in 1..16_384)
        JSONObject(file.readText())
    }.getOrNull()

    private fun validCpuManifest(directory: File): Boolean {
        if (!directory.resolve("manifest.json").exists()) return true
        val data = readManifest(directory) ?: return false
        return listOfNotNull(data, data.optJSONObject("recommended_runtime_options"), data.optJSONObject("profile")).all {
            (!it.has("steps") || it.optInt("steps", -1) == 5) && (!it.has("sid") || it.optInt("sid", -1) == 0)
        }
    }

    private fun validGpuManifest(directory: File): Boolean = runCatching {
        val data = readManifest(directory) ?: return false
        require(data.getInt("schema") == 1 && data.getString("kind") == "supertonic3-light5-gpu-fp32" &&
            data.getString("soc") == "SM8750" && data.getString("device") == "NX733J" && data.getString("precision") == "fp32" &&
            data.getInt("maxTextTokens") == 64 && data.getInt("maxLatentFrames") == 128 && data.getInt("vocoderFrames") == 64 &&
            data.getInt("leftContext") == 24 && data.getInt("sampleRate") == 44100 && data.getInt("samplesPerFrame") == 3072)
        val entries = data.getJSONArray("files")
        require(entries.length() == gpuFiles.size)
        val seen = mutableSetOf<String>()
        repeat(entries.length()) { index ->
            val entry = entries.getJSONObject(index)
            val expected = gpuFiles.single { it.name == entry.getString("file") }
            require(seen.add(expected.name) && expected.sha256 == entry.getString("sha256") &&
                directory.resolve(expected.destination).length() == entry.getLong("bytes"))
        }
        true
    }.getOrDefault(false)

    private fun validNpuManifest(directory: File): Boolean = runCatching {
        val data = readManifest(directory) ?: return false
        require(data.getInt("version") == 1 && data.getString("backend") == "qnn-htp" && data.getString("soc") == "SM8750" &&
            data.getString("qairtVersion") == "2.44.0.260225" && data.getString("vectorEstimatorSha256") == ESTIMATOR_SHA)
        val entries = data.getJSONArray("buckets")
        require(entries.length() == npuFiles.size)
        npuFiles.forEachIndexed { index, expected ->
            val entry = entries.getJSONObject(index)
            require(entry.getString("file") == expected.name && entry.getLong("bytes") == expected.bytes &&
                entry.getString("sha256") == expected.sha256 && entry.getInt("textTokens") == if (index == 0) 32 else 64)
            require(entry.getInt("latentFrames") == if (index == 0) 64 else 128)
        }
        true
    }.getOrDefault(false)
}
