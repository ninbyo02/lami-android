package io.github.ninbyo02.lami.models

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream

class PublicModelImportException(message: String) : IOException(message)

internal data class PublicModelSourceEntry(
    val name: String,
    val bytes: Long?,
    val open: () -> InputStream,
)

internal fun interface PublicModelSource {
    /** Entries are visited once. The visitor must fully consume an entry before advancing. */
    fun visit(visitor: (PublicModelSourceEntry) -> Unit)
}

internal class PublicModelZipSource(private val open: () -> InputStream) : PublicModelSource {
    override fun visit(visitor: (PublicModelSourceEntry) -> Unit) {
        ZipInputStream(open().buffered()).use { zip ->
            var entries = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++entries > MAX_SOURCE_ENTRIES) throw PublicModelImportException("ZIP に含まれるファイルが多すぎます。")
                checkedModelPath(entry.name.removeSuffix("/"))
                if (entry.isDirectory) {
                    // Never drain an untrusted, potentially huge directory or unknown file entry.
                    if (zip.read() != -1) throw PublicModelImportException("ZIP のフォルダ情報が不正です。")
                } else {
                    visitor(PublicModelSourceEntry(entry.name, entry.size.takeIf { it >= 0 }) {
                        object : FilterInputStream(zip) { override fun close() = Unit }
                    })
                }
            }
        }
    }
}

internal const val MAX_SOURCE_ENTRIES = 128
internal const val MAX_SOURCE_DEPTH = 3

internal fun checkedModelPath(path: String): String {
    if (path.isEmpty() || path.length > 256 || path.startsWith('/') || path.contains('\\') || path.contains(':') ||
        path.any { it.code < 32 } || path.split('/').any { it.isEmpty() || it == "." || it == ".." }
    ) throw PublicModelImportException("フォルダまたは ZIP に安全でないファイル名が含まれています。")
    return path
}

/**
 * Imports only a pinned recipe into a new directory. Existing data is verified and reused, never repaired
 * or replaced. All writes and cancellation happen in staging; the final publication is one atomic move.
 */
internal class PublicModelInstaller(
    root: Path,
    private val availableBytes: (Path) -> Long = { it.toFile().usableSpace },
    private val syncDirectory: (Path) -> Unit = { directory ->
        FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
    },
    private val atomicMove: (Path, Path) -> Unit = { source, target -> Files.move(source, target, ATOMIC_MOVE) },
) {
    private val root = root.toFile().canonicalFile.toPath()
    private val work = this.root.resolve(".public-model-import")

    fun installedDirectory(recipe: PublicModelRecipe, checkCancellation: () -> Unit = {}): java.io.File? {
        val target = resolveSafe(root, recipe.relativeDirectory)
        val candidate = if (Files.exists(target, NOFOLLOW_LINKS)) target else {
            recipe.legacyDirectories.map { resolveSafe(root, it) }.firstOrNull { Files.exists(it, NOFOLLOW_LINKS) }
        } ?: return null
        // Settings only reports saved data. Every install/reuse still checks the complete SHA-256.
        return if (matches(candidate, recipe, checkCancellation, verifyContents = false)) candidate.toFile() else null
    }

    fun install(
        recipe: PublicModelRecipe,
        source: PublicModelSource,
        checkCancellation: () -> Unit = {},
        onProgress: (PublicModelImportProgress) -> Unit = {},
    ): java.io.File {
        ensureDirectory(root)
        ensureDirectory(work)
        val lockPath = work.resolve("install.lock")
        if (Files.isSymbolicLink(lockPath)) throw PublicModelImportException("保存先を確認できません。")
        FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { channel ->
            val lock = try {
                channel.tryLock()
            } catch (_: java.nio.channels.OverlappingFileLockException) {
                null
            } ?: throw PublicModelImportException("別のモデルを取り込み中です。完了してから再度お試しください。")
            lock.use {
                checkCancellation()
                cleanStaleStages()
                return installLocked(recipe, source, checkCancellation, onProgress)
            }
        }
    }

    private fun installLocked(
        recipe: PublicModelRecipe,
        source: PublicModelSource,
        checkCancellation: () -> Unit,
        onProgress: (PublicModelImportProgress) -> Unit,
    ): java.io.File {
        onProgress(PublicModelImportProgress("確認中", 0, recipe.totalBytes ?: 0))
        val target = resolveSafe(root, recipe.relativeDirectory)
        val targetWasEmpty = Files.isDirectory(target, NOFOLLOW_LINKS) && isEmpty(target)
        if (Files.exists(target, NOFOLLOW_LINKS) && !targetWasEmpty) {
            if (!matches(target, recipe, checkCancellation)) throw conflict()
            return target.toFile()
        }
        for (legacyName in recipe.legacyDirectories) {
            val legacy = resolveSafe(root, legacyName)
            if (!Files.exists(legacy, NOFOLLOW_LINKS) || (Files.isDirectory(legacy, NOFOLLOW_LINKS) && isEmpty(legacy))) continue
            if (!matches(legacy, recipe, checkCancellation)) throw conflict()
            // An empty managed directory would otherwise hide the verified legacy bundle at runtime.
            if (targetWasEmpty) Files.delete(target)
            return legacy.toFile()
        }
        requireSpace(recipe.maximumBytes + MAX_METADATA_BYTES + FREE_SPACE_RESERVE)
        val stage = work.resolve("stage-${UUID.randomUUID()}")
        Files.createDirectory(stage)
        var committed = false
        var removedEmptyTarget = false
        try {
            copySource(recipe, source, stage, checkCancellation, onProgress)
            checkCancellation()
            ensureDirectory(target.parent)
            syncTreeDirectories(stage)
            syncDirectory(target.parent)
            onProgress(PublicModelImportProgress("保存中", recipe.totalBytes ?: payloadBytes(stage, recipe), recipe.totalBytes ?: payloadBytes(stage, recipe)))
            checkCancellation()
            if (targetWasEmpty) {
                // delete fails if another writer populated it; no existing content is removed.
                Files.delete(target)
                removedEmptyTarget = true
            } else if (Files.exists(target, NOFOLLOW_LINKS)) {
                throw conflict()
            }
            atomicMove(stage, target)
            committed = true
            syncDirectory(target.parent)
            return target.toFile()
        } finally {
            if (!committed) {
                deleteStage(stage)
                if (removedEmptyTarget && !Files.exists(target, NOFOLLOW_LINKS)) Files.createDirectory(target)
            }
        }
    }

    private fun copySource(
        recipe: PublicModelRecipe,
        source: PublicModelSource,
        stage: Path,
        checkCancellation: () -> Unit,
        onProgress: (PublicModelImportProgress) -> Unit,
    ) {
        val artifacts = recipe.files.associateBy { it.name }
        val allowed = artifacts.keys + METADATA_FILES
        val seen = mutableSetOf<String>()
        val sizes = mutableMapOf<String, Long>()
        var prefix: String? = null
        var copiedBytes = 0L
        var metadataBytes = 0L
        var lastProgressBytes = 0L
        val buffer = ByteArray(64 * 1024)
        source.visit { entry ->
            checkCancellation()
            val raw = checkedModelPath(entry.name)
            val entryPrefix = when {
                raw in allowed -> ""
                raw.substringAfter('/', "") in allowed -> raw.substringBefore('/') + "/"
                else -> throw PublicModelImportException("このモデル用ではないファイルが含まれています。配布バンドルのフォルダまたは ZIP を選んでください。")
            }
            if (prefix != null && prefix != entryPrefix) throw PublicModelImportException("ZIP 内のモデルのフォルダ構成が一致しません。")
            prefix = entryPrefix
            val name = raw.removePrefix(entryPrefix)
            if (!seen.add(name)) throw PublicModelImportException("同じファイルが重複しています。")
            val artifact = artifacts[name]
            val maximum = artifact?.maximumBytes ?: MAX_METADATA_FILE_BYTES
            if (entry.bytes != null && (entry.bytes > maximum || (artifact?.bytes != null && entry.bytes != artifact.bytes))) {
                throw PublicModelImportException("$name の容量が対応する配布版と一致しません。")
            }
            val destination = artifact?.destination ?: name.takeIf { it in PRESERVED_METADATA_FILES }
            val digest = artifact?.let { MessageDigest.getInstance("SHA-256") }
            var size = 0L
            onProgress(PublicModelImportProgress("取り込み中", copiedBytes, recipe.totalBytes ?: 0, name))
            val outputPath = destination?.let { resolveSafe(stage, it).also { path -> ensureDirectory(path.parent) } }
            val output = outputPath?.let { Files.newOutputStream(it, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS) }
            output.use { out ->
                entry.open().use { input ->
                    while (true) {
                        checkCancellation()
                        val read = input.read(buffer, 0, minOf(buffer.size.toLong(), maximum - size + 1).toInt())
                        if (read < 0) break
                        if (read == 0) continue
                        size += read
                        if (size > maximum) throw PublicModelImportException("$name の容量が対応する配布版と一致しません。")
                        if (artifact == null) {
                            metadataBytes += read
                            if (metadataBytes > MAX_METADATA_BYTES) throw PublicModelImportException("モデルの付属文書が大きすぎます。")
                        } else {
                            copiedBytes += read
                        }
                        out?.write(buffer, 0, read)
                        digest?.update(buffer, 0, read)
                        if (copiedBytes - lastProgressBytes >= 1024 * 1024) {
                            requireSpace(FREE_SPACE_RESERVE)
                            lastProgressBytes = copiedBytes
                            onProgress(PublicModelImportProgress("取り込み中", copiedBytes, recipe.totalBytes ?: 0, name))
                        }
                    }
                }
            }
            if (artifact != null) {
                if (size == 0L || (artifact.bytes != null && size != artifact.bytes)) {
                    throw PublicModelImportException("$name の容量が対応する配布版と一致しません。")
                }
                if (digest!!.digest().hex() != artifact.sha256) {
                    throw PublicModelImportException("$name の内容が対応する配布版と一致しません。")
                }
                sizes[name] = size
            }
            if (outputPath != null) syncFile(outputPath)
        }
        val missing = artifacts.keys - sizes.keys
        if (missing.isNotEmpty()) throw PublicModelImportException("必要なファイルがありません: ${missing.first()}")
        for ((name, bytes) in recipe.generatedFiles(sizes)) {
            checkCancellation()
            val path = resolveSafe(stage, name)
            ensureDirectory(path.parent)
            Files.write(path, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS)
            syncFile(path)
        }
        if (!recipe.validLayout(stage.toFile())) throw PublicModelImportException("モデルの構成情報が一致しません。")
    }

    private fun matches(directory: Path, recipe: PublicModelRecipe, checkCancellation: () -> Unit, verifyContents: Boolean = true): Boolean {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return false
        return try {
            val buffer = ByteArray(64 * 1024)
            for (artifact in recipe.files) {
                checkCancellation()
                val file = resolveSafe(directory, artifact.destination)
                if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return false
                val size = Files.size(file)
                if (size <= 0 || size > artifact.maximumBytes || (artifact.bytes != null && size != artifact.bytes)) return false
                if (!verifyContents) continue
                val digest = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
                    while (true) {
                        checkCancellation()
                        val read = input.read(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                    }
                }
                if (digest.digest().hex() != artifact.sha256) return false
            }
            recipe.validLayout(directory.toFile())
        } catch (_: IOException) {
            false
        }
    }

    private fun resolveSafe(parent: Path, relative: String): Path {
        checkedModelPath(relative)
        var current = parent
        for (part in relative.split('/')) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) throw PublicModelImportException("保存先にリンクが含まれています。")
        }
        return current
    }

    private fun ensureDirectory(directory: Path) {
        if (Files.exists(directory, NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw PublicModelImportException("保存先のフォルダを確認できません。")
        } else {
            directory.parent?.let { ensureDirectory(it) }
            Files.createDirectory(directory)
        }
    }

    private fun requireSpace(bytes: Long) {
        if (availableBytes(root) < bytes) throw PublicModelImportException("空き容量が不足しています。モデル本体の容量に加えて 10 MB 以上の空きを確保してください。")
    }

    private fun syncFile(path: Path) = FileChannel.open(path, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { it.force(true) }

    private fun syncTreeDirectories(stage: Path) {
        Files.walkFileTree(stage, object : SimpleFileVisitor<Path>() {
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                syncDirectory(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun cleanStaleStages() {
        Files.newDirectoryStream(work, "stage-*").use { stages ->
            for (stage in stages) if (STAGE_NAME.matches(stage.fileName.toString())) deleteStage(stage)
        }
    }

    private fun deleteStage(stage: Path) {
        if (!Files.exists(stage, NOFOLLOW_LINKS)) return
        Files.walkFileTree(stage, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun payloadBytes(directory: Path, recipe: PublicModelRecipe) = recipe.files.sumOf { Files.size(directory.resolve(it.destination)) }
    private fun isEmpty(directory: Path) = Files.newDirectoryStream(directory).use { !it.iterator().hasNext() }
    private fun conflict() = PublicModelImportException("保存先に別のモデル、学習済み音声、または未完成のデータがあります。既存データを保護するため上書きできません。")

    private companion object {
        const val MAX_METADATA_FILE_BYTES = 256L * 1024
        const val MAX_METADATA_BYTES = 1024L * 1024
        const val FREE_SPACE_RESERVE = 8L * 1024 * 1024
        val STAGE_NAME = Regex("stage-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val PRESERVED_METADATA_FILES = setOf(
            "README.md", "LICENSE", "NOTICE", "licenses/Supertonic-OpenRAIL-M.txt",
            "licenses/Supertonic-conversion-MIT.txt", "licenses/Apache-2.0.txt",
        )
        val METADATA_FILES = PRESERVED_METADATA_FILES + setOf(
            "manifest.json", "release-manifest.json", "runtime-requirements.json", ".gitattributes", "SHA256SUMS",
        )
    }
}

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
