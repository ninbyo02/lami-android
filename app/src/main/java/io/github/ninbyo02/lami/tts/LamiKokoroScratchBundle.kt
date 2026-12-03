package io.github.ninbyo02.lami.tts

import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

internal class LamiKokoroScratchBundle private constructor(
    private val files: Map<String, Asset>,
    val maxFrames: Int,
    val identity: String,
    val diagnosticOnly: Boolean,
) {
    private data class Asset(val file: File, val bytes: Long, val sha256: String)

    val textModel: File get() = files.getValue("text.onnx").file
    val renderModel: File get() = files.getValue("render.onnx").file

    /** Call on the synthesis worker before opening either graph. */
    fun verifyAndReadVocabulary(checkActive: () -> Unit = {}): LamiKokoroScratchVocabulary {
        for ((name, asset) in files) {
            checkActive()
            require(asset.file.length() == asset.bytes && hash(asset.file, checkActive) == asset.sha256) {
                "Kokoroのモデルファイル「$name」を確認できませんでした。"
            }
        }
        checkActive()
        return LamiKokoroScratchVocabulary.read(files.getValue("frontend.json").file)
    }

    companion object {
        private val REQUIRED_FILES = listOf("frontend.json", "render.onnx", "text.onnx")
        private val HASH = Regex("[0-9a-f]{64}")

        fun read(directory: File): LamiKokoroScratchBundle {
            val root = directory.canonicalFile
            val manifest = root.resolve("manifest.json").canonicalFile
            require(manifest == root.resolve("manifest.json") && manifest.isFile &&
                manifest.length() in 1L..1_048_576L) {
                "Kokoroの音声モデルが未導入です。"
            }
            val data = JSONObject(manifest.readText())
            val maxFrames = data.get("max_frames")
            require(data.get("format_version") == 1 && data.get("runtime") == "onnxruntime-cpu" &&
                data.get("opset") == 17 && data.get("origin") == "all-weights-random-initialized" &&
                data.get("teacher_forced") == false && data.get("strict_state_reload") == true &&
                data.get("sample_rate") == LamiPcmContract.SAMPLE_RATE && data.get("channels") == 1 &&
                data.get("samples_per_frame") == 600 && maxFrames is Int && maxFrames in 1..600 &&
                data.get("harmonics") == 9 && data.get("acoustic_channels") == 512 &&
                data.get("prosody_channels") == 640) { "Kokoroの音声モデル形式に対応していません。" }
            val checkpoint = data.getString("checkpoint_sha256")
            require(HASH.matches(checkpoint)) { "Kokoroのモデル識別情報が不正です。" }
            val fileEntries = data.getJSONObject("files")
            require(fileEntries.keys().asSequence().toSet() == REQUIRED_FILES.toSet()) {
                "Kokoroの音声モデルの構成が不正です。"
            }
            val assets = REQUIRED_FILES.associateWith { name ->
                val entry = fileEntries.getJSONObject(name)
                val file = root.resolve(name)
                val size = entry.get("bytes")
                val bytes = when (size) {
                    is Int -> size.toLong()
                    is Long -> size
                    else -> 0L
                }
                val digest = entry.getString("sha256")
                require(file.canonicalFile == file && file.isFile && bytes > 0 &&
                    file.length() == bytes && HASH.matches(digest)) {
                    "Kokoroのモデルファイル「$name」を確認できませんでした。"
                }
                Asset(file, bytes, digest)
            }
            val fingerprint = buildString {
                appendLine(checkpoint)
                appendLine("max_frames:$maxFrames")
                for ((name, asset) in assets) appendLine("$name:${asset.bytes}:${asset.sha256}")
            }
            val identity = hex(MessageDigest.getInstance("SHA-256").digest(fingerprint.toByteArray(Charsets.UTF_8)))
            require(!data.has("verified_payload_identity") || data.get("verified_payload_identity") == identity) {
                "Kokoroの試聴モデルの識別情報が一致しません。"
            }
            val diagnosticOnly = data.get("diagnostic_only")
            val qualityVerified = data.get("quality_verified")
            val androidVerified = data.get("android_device_verified")
            require(diagnosticOnly is Boolean && qualityVerified is Boolean && androidVerified is Boolean &&
                if (diagnosticOnly) !qualityVerified else qualityVerified && androidVerified) {
                "Kokoroの試聴モデルの検証情報が不正です。"
            }
            return LamiKokoroScratchBundle(assets, maxFrames, identity, diagnosticOnly)
        }

        private fun hash(file: File, checkActive: () -> Unit): String {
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
            return hex(digest.digest())
        }

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }
}

internal class LamiKokoroScratchVocabulary private constructor(private val ids: Map<String, Long>) {
    fun encode(phonemes: String): LongArray {
        val count = phonemes.codePointCount(0, phonemes.length)
        require(count in 1..(MAX_TOKENS - 2)) { "Kokoroで読み上げられる文章の長さを超えています。" }
        val tokens = LongArray(count + 2)
        var offset = 0
        for (index in 1..count) {
            val width = Character.charCount(phonemes.codePointAt(offset))
            val symbol = phonemes.substring(offset, offset + width)
            tokens[index] = requireNotNull(ids[symbol]) { "Kokoroが読めない音を含む文章です。" }
            offset += width
        }
        return tokens
    }

    fun splitAtWordBoundary(tokens: LongArray): Pair<LongArray, LongArray>? {
        val space = ids[" "] ?: return null
        val boundary = (2 until tokens.lastIndex - 1)
            .filter { tokens[it] == space && tokens[it - 1] != space && tokens[it + 1] != space }
            .minByOrNull { kotlin.math.abs(it - tokens.size / 2) } ?: return null
        val first = LongArray(boundary + 1)
        val second = LongArray(tokens.size - boundary)
        tokens.copyInto(first, endIndex = boundary)
        tokens.copyInto(second, destinationOffset = 1, startIndex = boundary + 1)
        return first to second
    }

    companion object {
        private const val MAX_TOKENS = 512

        fun read(file: File): LamiKokoroScratchVocabulary {
            require(file.length() in 1L..65_536L) { "Kokoroの音素辞書が不正です。" }
            val data = JSONObject(file.readText())
            require(data.getInt("bos_id") == 0 && data.getInt("eos_id") == 0 &&
                data.getInt("min_tokens") == 3 && data.getInt("max_tokens") == MAX_TOKENS) {
                "Kokoroの音素辞書形式に対応していません。"
            }
            val vocabulary = data.getJSONObject("vocab")
            require(vocabulary.length() in 1..512) { "Kokoroの音素辞書が不正です。" }
            val ids = vocabulary.keys().asSequence().associateWith { symbol ->
                val id = vocabulary.get(symbol)
                require(symbol.codePointCount(0, symbol.length) == 1 && id is Number &&
                    id.toLong() in 1L..65_535L && id.toDouble() == id.toLong().toDouble()) {
                    "Kokoroの音素辞書が不正です。"
                }
                id.toLong()
            }
            return LamiKokoroScratchVocabulary(ids)
        }
    }
}
