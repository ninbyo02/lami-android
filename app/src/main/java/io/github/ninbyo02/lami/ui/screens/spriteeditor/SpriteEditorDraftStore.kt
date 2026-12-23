package io.github.ninbyo02.lami.ui.screens.spriteeditor

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.AtomicFile
import android.util.Log
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.normalize
import io.github.ninbyo02.lami.sprite.SpriteImageLimits
import io.github.ninbyo02.lami.sprite.decodeSpritePng
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal data class SpriteEditorDraft(
    val bitmap: Bitmap,
    val config: SpriteSheetConfig?,
    val fromLegacyPng: Boolean = false,
    val applied: Boolean = false,
)

/** The image and its coordinates are committed together, including when a write is interrupted. */
internal class SpriteEditorDraftStore(directory: File, private val limits: SpriteImageLimits) {
    private val archive = AtomicFile(File(directory, "sprite_editor_autosave.zip"))
    private val legacy = File(directory, "sprite_editor_autosave.png")

    private fun hasArchive(): Boolean = archive.baseFile.exists() || File(archive.baseFile.path + ".bak").exists()

    fun exists(): Boolean = hasArchive() || legacy.exists()

    suspend fun load(): SpriteEditorDraft? = withContext(Dispatchers.IO) {
        mutex.withLock {
            var bitmap: Bitmap? = null
            runCatching {
                if (!hasArchive()) {
                    if (!legacy.exists()) return@runCatching null
                    return@runCatching SpriteEditorDraft(
                        decodeSpritePng(ImageDecoder.createSource(legacy), limits), null, fromLegacyPng = true,
                    )
                }
                var config: SpriteSheetConfig? = null
                var applied = false
                archive.openRead().use { input ->
                    ZipInputStream(input).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null) {
                            when (entry.name) {
                                "image.png" -> {
                                    require(bitmap == null) { "Duplicate draft image" }
                                    bitmap = decodeArchiveImage(zip)
                                }
                                "config.json" -> {
                                    val bytes = zip.readNBytes(MAX_CONFIG_BYTES + 1)
                                    require(bytes.size <= MAX_CONFIG_BYTES) { "Draft configuration is too large" }
                                    config = requireNotNull(SpriteSheetConfig.fromJson(bytes.toString(Charsets.UTF_8)))
                                }
                                "applied" -> applied = true
                            }
                            zip.closeEntry()
                            entry = zip.nextEntry
                        }
                    }
                }
                val decoded = requireNotNull(bitmap)
                val migrated = config?.let {
                    require(it.validateNormalGeometry() == null)
                    it.normalize()
                }
                require(migrated?.fitsImage(decoded.width, decoded.height) != false)
                SpriteEditorDraft(decoded, migrated, applied = applied)
            }.onFailure {
                bitmap?.recycle()
                Log.w("SpriteEditorDraftStore", "Unable to load sprite editor draft", it)
            }.getOrNull()
        }
    }

    // ImageDecoder needs a seekable source. Stage the ZIP entry with a fixed-size buffer and
    // a byte limit, then validate its PNG header before any pixel allocation.
    private fun decodeArchiveImage(zip: ZipInputStream): Bitmap {
        val file = File.createTempFile("sprite-draft-", ".png", archive.baseFile.parentFile)
        try {
            // Allow 16-bit RGBA data plus PNG overhead. Drafts written by this app are ARGB_8888.
            val maxEncodedBytes = limits.maxPixels * 8L + 1024 * 1024
            file.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var written = 0L
                while (true) {
                    val count = zip.read(buffer)
                    if (count < 0) break
                    written += count
                    require(written <= maxEncodedBytes) { "Draft PNG is too large" }
                    output.write(buffer, 0, count)
                }
            }
            return decodeSpritePng(ImageDecoder.createSource(file), limits)
        } finally {
            file.delete()
        }
    }

    suspend fun save(
        bitmap: Bitmap,
        config: SpriteSheetConfig?,
        applied: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!limits.accepts(bitmap.width, bitmap.height) || config?.fitsImage(bitmap.width, bitmap.height) == false) {
                return@withLock false
            }
            runCatching {
                val configBytes = config?.toJson()?.toByteArray(Charsets.UTF_8)
                require(configBytes == null || configBytes.size <= MAX_CONFIG_BYTES) { "Draft configuration is too large" }
                archive.baseFile.parentFile?.mkdirs()
                val output = archive.startWrite()
                try {
                    // AtomicFile finishes and closes the actual file only after the ZIP is complete.
                    ZipOutputStream(object : FilterOutputStream(output) {
                        override fun close() = flush()
                    }).use { zip ->
                        zip.putNextEntry(ZipEntry("image.png"))
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, zip))
                        zip.closeEntry()
                        if (configBytes != null) {
                            zip.putNextEntry(ZipEntry("config.json"))
                            zip.write(configBytes)
                            zip.closeEntry()
                        }
                        if (applied) {
                            zip.putNextEntry(ZipEntry("applied"))
                            zip.closeEntry()
                        }
                    }
                    archive.finishWrite(output)
                } catch (failure: Throwable) {
                    archive.failWrite(output)
                    throw failure
                }
                true
            }.onFailure { Log.w("SpriteEditorDraftStore", "Unable to save sprite editor draft", it) }.getOrDefault(false)
        }
    }

    private companion object {
        const val MAX_CONFIG_BYTES = 1024 * 1024
        val mutex = Mutex()
    }
}
