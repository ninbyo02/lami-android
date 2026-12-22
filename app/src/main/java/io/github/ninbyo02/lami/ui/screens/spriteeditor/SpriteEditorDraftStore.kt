package io.github.ninbyo02.lami.ui.screens.spriteeditor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import android.util.Log
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.normalize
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
internal class SpriteEditorDraftStore(directory: File) {
    private val archive = AtomicFile(File(directory, "sprite_editor_autosave.zip"))
    private val legacy = File(directory, "sprite_editor_autosave.png")

    private fun hasArchive(): Boolean = archive.baseFile.exists() || File(archive.baseFile.path + ".bak").exists()

    fun exists(): Boolean = hasArchive() || legacy.exists()

    suspend fun load(): SpriteEditorDraft? = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                if (!hasArchive()) {
                    if (!legacy.exists()) return@runCatching null
                    return@runCatching BitmapFactory.decodeFile(legacy.path)?.let {
                        SpriteEditorDraft(ensureArgb8888(it), null, fromLegacyPng = true)
                    }
                }
                var bitmap: Bitmap? = null
                var config: SpriteSheetConfig? = null
                var applied = false
                archive.openRead().use { input ->
                    ZipInputStream(input).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null) {
                            when (entry.name) {
                                "image.png" -> bitmap = BitmapFactory.decodeStream(zip)
                                "config.json" -> config = requireNotNull(
                                    SpriteSheetConfig.fromJson(zip.readBytes().toString(Charsets.UTF_8)),
                                )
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
                SpriteEditorDraft(ensureArgb8888(decoded), migrated, applied = applied)
            }.onFailure { Log.w("SpriteEditorDraftStore", "Unable to load sprite editor draft", it) }.getOrNull()
        }
    }

    suspend fun save(
        bitmap: Bitmap,
        config: SpriteSheetConfig?,
        applied: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (config?.fitsImage(bitmap.width, bitmap.height) == false) return@withLock false
            runCatching {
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
                        if (config != null) {
                            zip.putNextEntry(ZipEntry("config.json"))
                            zip.write(config.toJson().toByteArray(Charsets.UTF_8))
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
        val mutex = Mutex()
    }
}
