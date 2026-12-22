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
    ): VerifiedModel {
        manifest.requireInstallable()
        check(approvalPolicy.isApproved(manifest)) { "model manifest is not allowlisted" }
        try {
            cancellation.check()
            return synchronized(rootMonitor) {
                cancellation.check()
                withFileSystemLock {
                    installLocked(manifest, cancellation)
                }
            }
        } catch (_: CancellationException) {
            throw SanitizedInstallationCancellation()
        }
    }

    fun removeCorruptInstallation(manifest: ModelArtifactManifest): Boolean {
        manifest.requireInstallable()
        check(approvalPolicy.isApproved(manifest)) { "model manifest is not allowlisted" }
        return synchronized(rootMonitor) {
            withFileSystemLock {
                val target = targetFor(manifest)
                if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    false
                } else {
                    try {
                        VerifiedModel.fromVerifiedInstallation(manifest, target, verifier)
                        false
                    } catch (_: ModelInstallationException) {
                        deleteTree(target)
                        syncDirectory(target.parent)
                        cleanEmptyParents(target.parent, manifest)
                        true
                    }
                }
            }
        }
    }

    private fun installLocked(
        manifest: ModelArtifactManifest,
        cancellation: CopyCancellationCheck,
    ): VerifiedModel {
        cancellation.check()
        cleanStaleTemps()
        cancellation.check()
        val target = targetFor(manifest)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return VerifiedModel.fromVerifiedInstallation(manifest, target, verifier, cancellation)
        }

        createDirectoriesSafely(target.parent)
        val temp = root.resolve(".tmp-${UUID.randomUUID()}")
        var moved = false
        try {
            cancellation.check()
            Files.createDirectory(temp)
            copyDeclaredFiles(manifest, temp, cancellation)
            cancellation.check()
            writeCompletionMarker(temp, manifest.contentFingerprint)
            verifier.verifyInstallationTree(manifest, temp, cancellation)
            syncDirectory(temp)
            cancellation.check()
            try {
                atomicMove.move(temp, target)
                moved = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Error) {
                if (failure.isFatalModelFailure()) throw failure
                throw operationFailure("atomic-move", failure)
            } catch (failure: Throwable) {
                throw operationFailure("atomic-move", failure)
            }
            syncDirectory(target.parent)
            syncDirectory(root)
            return VerifiedModel.fromVerifiedInstallation(manifest, target, verifier, cancellation)
        } catch (cancelled: CancellationException) {
            if (moved) {
                // A fresh installation has not completed verification yet. Roll back its own
                // published directory while the installer still holds both locks.
                deleteTreeBestEffort(target)
                cleanEmptyParentsBestEffort(target.parent, manifest)
            }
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
            if (!moved) {
                deleteTreeBestEffort(temp)
                cleanEmptyParentsBestEffort(target.parent, manifest)
            }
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
