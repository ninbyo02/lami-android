package io.github.ninbyo02.lami.asr.platform.sva

import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** Only the language-model member is consumed. APKs are never installed or loaded as code. */
internal object SvaLanguageModelFile {
    const val ASSET_PATH = "assets/default.lm"
    private const val MAX_BYTES = 16 * 1024 * 1024

    fun read(source: InputStream): ByteArray = BufferedInputStream(source).use { input ->
        if (isZip(input)) {
            ZipInputStream(input).use { archive ->
                generateSequence { archive.nextEntry }.firstOrNull { it.name == ASSET_PATH }
                    ?: error("UDK language model missing from APK")
                archive.readNBytes(MAX_BYTES + 1)
            }
        } else input.readNBytes(MAX_BYTES + 1)
    }

    fun read(file: File): ByteArray {
        return file.inputStream().buffered().use { input ->
            if (isZip(input)) readApk(file) ?: error("UDK language model missing from APK")
            else input.readNBytes(MAX_BYTES + 1)
        }
    }

    fun readApk(file: File): ByteArray? = ZipFile(file).use { apk ->
        val entry = apk.getEntry(ASSET_PATH) ?: return@use null
        if (entry.isDirectory || entry.size > MAX_BYTES) return@use null
        apk.getInputStream(entry).use { it.readNBytes(MAX_BYTES + 1) }
    }

    private fun isZip(input: BufferedInputStream): Boolean {
        input.mark(4)
        val first = input.read()
        val second = input.read()
        input.reset()
        return first == 'P'.code && second == 'K'.code
    }
}
