package io.github.ninbyo02.lami.tts

import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/** The tested 24 kHz Japanese CustomVoice release, including the LAMI speaker weights. */
internal class LamiQwenBundleContract private constructor(
    val root: File,
    val manifest: JSONObject,
    private val assets: Map<File, String>,
) {
    companion object {
        const val MAIN = "stateless-28-int4-cache256-et14.pte"
        const val CP = "cp-stateless-fp32-cache32-et14.pte"
        const val DECODER = "speech-decoder-dynamic-et14.pte"
        const val MAIN_CAPACITY = 256
        const val CP_CAPACITY = 32
        const val SAMPLES_PER_FRAME = 1920

        private const val MANIFEST = "voice-text-bundle.json"
        private const val MANIFEST_SHA256 = "0f9f647a3c2c39d7682b8769ef3bc8aa8327f93742e8ba59b2d35f1ec31c2bca"
        private const val MANIFEST_MAX_BYTES = 4L * 1024 * 1024

        fun read(directory: File): LamiQwenBundleContract {
            val root = directory.canonicalFile
            require(root == directory) { "Qwen3-TTS のモデル配置先が不正です" }
            val file = resolveFile(root, MANIFEST)
            require(file.length() <= MANIFEST_MAX_BYTES) { "Qwen3-TTS のモデル定義が大きすぎます" }
            val bytes = file.readBytes()
            val identity = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
            require(identity == MANIFEST_SHA256) { "検証済みの Qwen3-TTS LAMI 参照モデルを配置してください" }
            val data = JSONObject(bytes.toString(Charsets.UTF_8))
            val hashes = data.getJSONObject("sha256")
            val assets = hashes.keys().asSequence().sorted().associate { name ->
                resolveFile(root, name) to hashes.getString(name)
            }
            return LamiQwenBundleContract(root, data, assets)
        }

        private fun resolveFile(root: File, name: String): File {
            val expected = root.resolve(name)
            val file = expected.canonicalFile
            require(file == expected && file.isFile && file.length() > 0) {
                "Qwen3-TTS のモデルファイルが見つかりません ($name)"
            }
            return file
        }
    }

    suspend fun verify(checkActive: suspend () -> Unit) = verifyQwenAssets(root, assets, checkActive)
}

internal suspend fun verifyQwenAssets(root: File, assets: Map<File, String>, checkActive: suspend () -> Unit) {
    val stamps = assets.keys.associateWith { it.length() to it.lastModified() }
    val bytes = ByteArray(1024 * 1024)
    for ((file, expected) in assets) {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            while (true) {
                checkActive()
                val size = input.read(bytes)
                if (size == -1) break
                digest.update(bytes, 0, size)
            }
        }
        require(digest.digest().toHex() == expected) {
            "Qwen3-TTS のモデルファイルを再配置してください (${file.relativeTo(root)})"
        }
    }
    check(stamps.all { (file, stamp) -> stamp == (file.length() to file.lastModified()) }) {
        "検証中に Qwen3-TTS のモデルファイルが変更されました"
    }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
