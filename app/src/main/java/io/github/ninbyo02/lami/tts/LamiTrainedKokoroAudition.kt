package io.github.ninbyo02.lami.tts

import android.content.Context
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

private const val MODEL_DIRECTORY = "local_models/tts_audition/kokoro-trained/lami-shared12"
private const val MODEL_NAME = "model.litertlm"
private const val TRAINED_STYLE_SHA256 = "4f8b06f9d1de8000285a83934053d844cede616be69a46eca21f19d4e9f10ac4"
private val SHA256 = Regex("[0-9a-f]{64}")

internal fun trainedKokoroAuditionModels(context: Context): List<VoiceAuditionModel> {
    val model = runCatching { TrainedKokoroBundle.read(context.filesDir) }
    val unavailable = model.exceptionOrNull()?.let { failure ->
        (failure as? IllegalArgumentException)?.message ?: "Kokoroの音声モデルを確認できませんでした。"
    }
    return listOf(
        VoiceAuditionModel(
            id = "kokoro-trained-lami-shared12",
            label = "Kokoro 日本語・ラミィ調整版",
            detail = "ラミィの音声12本で声色と抑揚を調整したモデルです。通信権限のない専用プロセスで合成します。",
            unavailableReason = unavailable,
            open = { LamiKokoroOfflineSession(context.applicationContext) },
            splitText = VoiceAuditionTextChunks::split,
        ),
    )
}

internal class TrainedKokoroBundle private constructor(
    val file: File,
    private val bytes: Long,
    val sha256: String,
) {
    fun verify(checkActive: () -> Unit) {
        require(file.canonicalFile == file && file.isFile && file.length() == bytes) {
            "Kokoroの音声モデルを確認できませんでした。"
        }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        checkActive()
        require(digest.digest().joinToString("") { "%02x".format(it) } == sha256) {
            "Kokoroの音声モデルがマニフェストと一致しません。"
        }
    }

    companion object {
        const val VOICE_ID = "jf_alpha"
        const val LOCALE = "ja"

        fun read(filesDir: File): TrainedKokoroBundle {
            val directory = filesDir.canonicalFile.resolve(MODEL_DIRECTORY)
            require(directory.canonicalFile == directory) { "Kokoroの音声モデルの配置が不正です。" }
            val manifest = directory.resolve("manifest.json")
            require(manifest.canonicalFile == manifest && manifest.isFile && manifest.length() in 1L..65_536L) {
                "Kokoroのラミィ調整版が未導入です。"
            }
            val data = JSONObject(manifest.readText())
            require(data.get("format_version") == 1 && data.get("runtime") == "mediapipe-kokoro-cpu" &&
                data.get("runtime_version") == "1.2.2" && data.get("locale") == LOCALE &&
                data.get("voice_id") == VOICE_ID && data.get("sample_rate") == LamiPcmContract.SAMPLE_RATE &&
                data.get("channels") == 1 && data.getJSONObject("source").get("style_sha256") == TRAINED_STYLE_SHA256) {
                "Kokoroのラミィ調整版に対応する音声モデルではありません。"
            }
            val files = data.getJSONObject("files")
            val model = files.getJSONObject(MODEL_NAME)
            val bytes = model.getLong("bytes")
            val sha256 = model.getString("sha256")
            val file = directory.resolve(MODEL_NAME)
            require(files.length() == 1 && file.canonicalFile == file && file.isFile &&
                bytes == 294_783_298L && file.length() == bytes && SHA256.matches(sha256)) {
                "Kokoroの音声モデルを確認できませんでした。"
            }
            return TrainedKokoroBundle(file, bytes, sha256)
        }
    }
}
