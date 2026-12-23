package io.github.ninbyo02.lami.asr.foundation.model

import io.github.ninbyo02.lami.asr.foundation.asr.VerifiedModel
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

fun interface DirectorySync {
    fun sync(directory: Path)

    companion object {
        val NO_OP = DirectorySync { }
        val NIO = DirectorySync { directory ->
            FileChannel.open(directory, StandardOpenOption.READ).use { channel ->
                channel.force(true)
            }
        }
    }
}

fun interface AtomicDirectoryMove {
    fun move(source: Path, target: Path)

    companion object {
        val NIO = AtomicDirectoryMove { source, target ->
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw java.nio.file.FileAlreadyExistsException("model target")
            }
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
        }
    }
}

class ModelInstallationException internal constructor(message: String) :
    IllegalStateException(message)

class AtomicModelInstaller(
    root: Path,
    private val source: ModelArtifactSource,
    private val verifier: ModelArtifactVerifier = ModelArtifactVerifier(),
    private val approvalPolicy: ModelApprovalPolicy = ModelApprovalPolicy.DENY_ALL,
    private val directorySync: DirectorySync = DirectorySync.NIO,
    private val atomicMove: AtomicDirectoryMove = AtomicDirectoryMove.NIO,
) {
    private val root = root.toAbsolutePath().normalize()
    private val rootMonitor = ROOT_MONITORS.computeIfAbsent(this.root.toString()) { Any() }

    fun install(
        manifest: ModelArtifactManifest,
        cancellation: CopyCancellationCheck = CopyCancellationCheck.NONE,
    ): VerifiedModel = install(manifest, cancellation, afterInstall = {})

    internal fun install(
        manifest: ModelArtifactManifest,
        cancellation: CopyCancellationCheck,
        afterInstall: () -> Unit,
    ): VerifiedModel = withModelLock(manifest, cancellation) { target ->
        installLocked(manifest, target, cancellation).also { afterInstall() }
    }

    internal fun isInstalledAndVerified(
        manifest: ModelArtifactManifest,
        cancellation: CopyCancellationCheck,
        afterVerification: () -> Unit = {},
    ): Boolean = withModelLock(manifest, cancellation) { target ->
        if (recoverVerifiedInstallation(manifest, target, cancellation) == null) {
            false
        } else {
            afterVerification()
            true
        }
    }

    fun removeInstallation(manifest: ModelArtifactManifest, afterRemoval: () -> Unit = {}) {
        withModelLock(manifest) { target ->
            removeInstallationLocked(manifest, target)
            afterRemoval()
        }
    }

    fun removeCorruptInstallation(manifest: ModelArtifactManifest): Boolean =
        withModelLock(manifest) { target ->
            if (recoverVerifiedInstallation(manifest, target, CopyCancellationCheck.NONE) != null ||
                !Files.exists(target, LinkOption.NOFOLLOW_LINKS)
            ) {
                false
            } else {
                removeInstallationLocked(manifest, target)
                true
            }
        }

    private fun <T> withModelLock(
        manifest: ModelArtifactManifest,
        cancellation: CopyCancellationCheck = CopyCancellationCheck.NONE,
        block: (Path) -> T,
    ): T {
        manifest.requireInstallable()
        check(approvalPolicy.isApproved(manifest)) { "model manifest is not allowlisted" }
        try {
            cancellation.check()
            return synchronized(rootMonitor) {
                cancellation.check()
                withFileSystemLock {
                    cancellation.check()
                    cleanStaleTemps()
                    cancellation.check()
                    block(targetFor(manifest))
                }
            }
        } catch (_: CancellationException) {
            throw SanitizedInstallationCancellation()
        }
    }

    private fun installLocked(
        manifest: ModelArtifactManifest,
        target: Path,
        cancellation: CopyCancellationCheck,
    ): VerifiedModel {
        recoverVerifiedInstallation(manifest, target, cancellation)?.let { return it }
        val replacing = Files.exists(target, LinkOption.NOFOLLOW_LINKS)
        val backup = repairBackupFor(target)
        createDirectoriesSafely(target.parent)
        val temp = root.resolve("$TEMP_PREFIX${UUID.randomUUID()}")
        var backedUp = false
        var published = false
        var verified = false
        try {
            cancellation.check()
            Files.createDirectory(temp)
            copyDeclaredFiles(manifest, temp, cancellation)
            cancellation.check()
            writeCompletionMarker(temp, manifest.contentFingerprint)
            verifier.verifyInstallationTree(manifest, temp, cancellation)
            syncDirectory(temp)
            cancellation.check()
            if (replacing) {
                moveDirectory(target, backup)
                backedUp = true
                syncDirectory(target.parent)
                cancellation.check()
            }
            moveDirectory(temp, target)
            published = true
            syncDirectory(target.parent)
            syncDirectory(root)
            val model = VerifiedModel.fromVerifiedInstallation(manifest, target, verifier, cancellation)
            verified = true
            if (backedUp) deleteTreeBestEffort(backup)
            return model
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ModelInstallationException) {
            throw failure
        } catch (failure: ModelArtifactVerificationException) {
            throw verificationAsInstallationFailure(failure)
        } catch (failure: Error) {
            if (failure.isFatalModelFailure()) throw failure
            throw operationFailure("install", failure)
        } catch (failure: Throwable) {
            throw operationFailure("install", failure)
        } finally {
            if (!verified) {
                if (backedUp) {
                    restoreBackupBestEffort(target, backup, published)
                } else if (published) {
                    deleteTreeBestEffort(target)
                }
            }
            if (!published) deleteTreeBestEffort(temp)
            if (!verified) {
                cleanEmptyParentsBestEffort(target.parent, manifest)
            }
        }
    }

    private fun recoverVerifiedInstallation(
        manifest: ModelArtifactManifest,
        target: Path,
        cancellation: CopyCancellationCheck,
    ): VerifiedModel? {
        // A process can stop after either rename. Keep a verified published model,
        // or restore the previous tree before retrying with a new source.
        val backup = repairBackupFor(target)
        val existing = verifyIfPresent(manifest, target, cancellation)
        if (existing != null) {
            if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) deleteTreeBestEffort(backup)
            return existing
        }
        if (!Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) return null
        cancellation.check()
        ensureNoSymlinkComponents(backup)
        deleteTree(target)
        moveDirectory(backup, target)
        syncDirectory(target.parent)
        return verifyIfPresent(manifest, target, cancellation)
    }

    private fun verifyIfPresent(
        manifest: ModelArtifactManifest,
        target: Path,
        cancellation: CopyCancellationCheck,
    ): VerifiedModel? {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return null
        return try {
            VerifiedModel.fromVerifiedInstallation(manifest, target, verifier, cancellation)
        } catch (_: ModelInstallationException) {
            cancellation.check()
            null
        }
    }

    private fun repairBackupFor(target: Path): Path =
        target.resolveSibling(".repair-backup-${target.fileName}")

    private fun restoreBackupBestEffort(target: Path, backup: Path, published: Boolean) {
        try {
            if (published) deleteTree(target)
            moveDirectory(backup, target)
            syncDirectory(target.parent)
        } catch (_: Throwable) {
            // Keep the backup for recovery on the next locked operation.
        }
    }

    private fun removeInstallationLocked(manifest: ModelArtifactManifest, target: Path) {
        val backup = repairBackupFor(target)
        // Remove an interrupted repair's backup first so it cannot resurrect the removed model.
        if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
            deleteTree(backup)
            syncDirectory(target.parent)
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            deleteTree(target)
            syncDirectory(target.parent)
        }
        cleanEmptyParents(target.parent, manifest)
    }

    private fun moveDirectory(source: Path, target: Path) {
        try {
            atomicMove.move(source, target)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (failure.isFatalModelFailure()) throw failure
            throw operationFailure("atomic-move", failure)
        }
    }

    private fun copyDeclaredFiles(
        manifest: ModelArtifactManifest,
        temp: Path,
        cancellation: CopyCancellationCheck,
    ) {
        val buffer = ByteArray(64 * 1024)
        ModelFileRole.entries.forEach { role ->
            cancellation.check()
            val file = manifest.filesByRole.getValue(role)
            val destination = temp.resolve(file.relativePath).normalize()
            check(destination.startsWith(temp)) { "model destination escaped temp" }
            Files.createDirectories(destination.parent)
            try {
                source.open(file.relativePath).use { input ->
                    FileChannel.open(
                        destination,
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE,
                    ).use { channel ->
                        val output = Channels.newOutputStream(channel)
                        verifier.copyAndVerify(file, input, output, cancellation, buffer)
                        output.flush()
                        channel.force(true)
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: ModelArtifactVerificationException) {
                // Closing a cancelled document descriptor can surface as an I/O failure.
                cancellation.check()
                throw verificationAsInstallationFailure(failure)
            } catch (failure: Error) {
                if (failure.isFatalModelFailure()) throw failure
                throw ModelInstallationException(
                    "model installation failed: role=${role.safeName()} type=${failure.safeType()}",
                )
            } catch (failure: Throwable) {
                cancellation.check()
                throw ModelInstallationException(
                    "model installation failed: role=${role.safeName()} type=${failure.safeType()}",
                )
            }
        }
    }

    private fun writeCompletionMarker(temp: Path, fingerprint: String) {
        val marker = temp.resolve(MODEL_COMPLETION_MARKER)
        FileChannel.open(
            marker,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        ).use { channel ->
            val bytes = fingerprint.toByteArray(StandardCharsets.UTF_8)
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                channel.write(buffer)
            }
            channel.force(true)
        }
    }

    private fun targetFor(manifest: ModelArtifactManifest): Path {
        val target = root.resolve(manifest.id)
            .resolve(manifest.version)
            .resolve(manifest.contentFingerprint)
            .normalize()
        check(target.startsWith(root)) { "model target escaped root" }
        ensureNoSymlinkComponents(target)
        return target
    }

    private fun cleanStaleTemps() {
        Files.list(root).use { paths ->
            val iterator = paths.iterator()
            while (iterator.hasNext()) {
                val candidate = iterator.next()
                if (candidate.fileName.toString().startsWith(TEMP_PREFIX)) {
                    deleteTree(candidate)
                    syncDirectory(root)
                }
            }
        }
    }

    private fun cleanEmptyParentsBestEffort(start: Path?, manifest: ModelArtifactManifest) {
        try {
            cleanEmptyParents(start, manifest)
        } catch (_: Throwable) {
            // Best-effort rollback cannot replace the primary failure.
        }
    }

    private fun cleanEmptyParents(start: Path?, manifest: ModelArtifactManifest) {
        val versionDirectory = root.resolve(manifest.id).resolve(manifest.version)
        val idDirectory = root.resolve(manifest.id)
        listOf(start, versionDirectory, idDirectory).filterNotNull().distinct().forEach { directory ->
            if (directory.startsWith(root) && directory != root && isEmptyDirectory(directory)) {
                Files.deleteIfExists(directory)
                directory.parent?.let(::syncDirectory)
            }
        }
    }

    private fun isEmptyDirectory(path: Path): Boolean {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false
        return Files.list(path).use { paths -> !paths.findAny().isPresent }
    }

    private fun createDirectoriesSafely(directory: Path) {
        ensureNoSymlinkComponents(directory)
        val missing = mutableListOf<Path>()
        var candidate: Path? = directory
        while (candidate != null && !Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            missing.add(candidate)
            candidate = candidate.parent
        }
        try {
            Files.createDirectories(directory)
        } catch (failure: Error) {
            if (failure.isFatalModelFailure()) throw failure
            throw operationFailure("create-directory", failure)
        } catch (failure: Throwable) {
            throw operationFailure("create-directory", failure)
        }
        ensureNoSymlinkComponents(directory)
        check(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            "model installation failed: reason=unsafe-directory"
        }
        missing.asReversed().forEach { created ->
            created.parent?.let(::syncDirectory)
        }
    }

    private fun ensureNoSymlinkComponents(path: Path) {
        var current = path.root ?: throw ModelInstallationException(
            "model installation failed: reason=unsafe-directory",
        )
        path.forEach { component ->
            current = current.resolve(component)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current)) {
                    throw ModelInstallationException(
                        "model installation failed: reason=unsafe-directory",
                    )
                }
            }
        }
    }

    private fun syncDirectory(directory: Path) {
        try {
            directorySync.sync(directory)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Error) {
            if (failure.isFatalModelFailure()) throw failure
            throw operationFailure("directory-sync", failure)
        } catch (failure: Throwable) {
            throw operationFailure("directory-sync", failure)
        }
    }

    private fun <T> withFileSystemLock(block: () -> T): T {
        createDirectoriesSafely(root)
        val lockPath = root.resolve(LOCK_FILE)
        val lockExisted = Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)
        if (lockExisted &&
            (Files.isSymbolicLink(lockPath) ||
                !Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS))
        ) {
            throw ModelInstallationException("model installation failed: reason=unsafe-lock")
        }
        try {
            return FileChannel.open(
                lockPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            ).use { channel ->
                if (!lockExisted) syncDirectory(root)
                channel.lock().use { block() }
            }
        } catch (failure: ModelInstallationException) {
            throw failure
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Error) {
            if (failure.isFatalModelFailure()) throw failure
            throw operationFailure("lock", failure)
        } catch (failure: Throwable) {
            throw operationFailure("lock", failure)
        }
    }

    private fun deleteTreeBestEffort(path: Path) {
        try {
            val parent = path.parent
            deleteTree(path)
            parent?.let(::syncDirectory)
        } catch (_: Throwable) {
            // Best-effort rollback cannot replace the primary failure.
        }
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(path).use { paths ->
            val entries = mutableListOf<Path>()
            paths.forEach(entries::add)
            entries.asReversed().forEach(Files::deleteIfExists)
        }
    }

    private fun verificationAsInstallationFailure(failure: ModelArtifactVerificationException) =
        ModelInstallationException(
            "model installation failed: ${failure.safeDetail}",
        )

    private fun operationFailure(operation: String, failure: Throwable) =
        ModelInstallationException(
            "model installation failed: operation=$operation type=${failure.safeType()}",
        )

    private class SanitizedInstallationCancellation :
        CancellationException("model installation cancelled")

    private companion object {
        const val LOCK_FILE = ".installer.lock"
        const val TEMP_PREFIX = ".tmp-"
        val ROOT_MONITORS = ConcurrentHashMap<String, Any>()
    }
}
