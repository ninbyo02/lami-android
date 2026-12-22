package io.github.ninbyo02.lami.asr.foundation.model

import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.CancellationException

fun interface ModelArtifactSource {
    fun open(relativePath: String): InputStream
}

fun interface CopyCancellationCheck {
    fun check()

    companion object {
        val NONE = CopyCancellationCheck { }
    }
}

class ModelArtifactVerificationException internal constructor(
    internal val safeDetail: String,
) : IllegalStateException("model verification failed: $safeDetail")

class ModelArtifactVerifier(
    private val bufferSize: Int = MAX_BUFFER_SIZE,
) {
    init {
        require(bufferSize in 1..MAX_BUFFER_SIZE) { "model verification buffer is invalid" }
    }

    fun verify(
        manifest: ModelArtifactManifest,
        source: ModelArtifactSource,
        cancellation: CopyCancellationCheck = CopyCancellationCheck.NONE,
    ) {
        manifest.requireInstallable()
        val buffer = ByteArray(bufferSize)
        ModelFileRole.entries.forEach { role ->
            val file = manifest.filesByRole.getValue(role)
            verifySourceFile(file, source, cancellation, buffer)
        }
    }

    internal fun verifyInstallation(
        manifest: ModelArtifactManifest,
        root: Path,
        cancellation: CopyCancellationCheck,
    ) {
        verifyInstallationTree(manifest, root, cancellation)
        verifyCompletionMarker(manifest, root, cancellation)
        val source = ModelArtifactSource { relativePath ->
            val path = root.resolve(relativePath).normalize()
            check(path.parent == root) { "verified model path escaped root" }
            Channels.newInputStream(
                Files.newByteChannel(
                    path,
                    setOf<OpenOption>(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
                ),
            )
        }
        verify(manifest, source, cancellation)
        cancellation.check()
    }

    internal fun verifyInstallationTree(
        manifest: ModelArtifactManifest,
        root: Path,
        cancellation: CopyCancellationCheck,
    ) = verifyMetadata("verify-tree") {
        cancellation.check()
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw ModelArtifactVerificationException("reason=unexpected-tree")
        }
        val expected = manifest.filesByRole.values.mapTo(mutableSetOf()) { it.relativePath }
        expected.add(MODEL_COMPLETION_MARKER)
        Files.list(root).use { entries ->
            val iterator = entries.iterator()
            while (iterator.hasNext()) {
                cancellation.check()
                val entry = iterator.next()
                if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) ||
                    !expected.remove(entry.fileName.toString())
                ) {
                    throw ModelArtifactVerificationException("reason=unexpected-tree")
                }
            }
        }
        if (expected.isNotEmpty()) {
            throw ModelArtifactVerificationException("reason=unexpected-tree")
        }
    }

    private fun verifyCompletionMarker(
        manifest: ModelArtifactManifest,
        root: Path,
        cancellation: CopyCancellationCheck,
    ) = verifyMetadata("read-marker") {
        cancellation.check()
        val marker = root.resolve(MODEL_COMPLETION_MARKER)
        if (Files.size(marker) != FINGERPRINT_LENGTH.toLong()) {
            throw ModelArtifactVerificationException("reason=marker")
        }
        Files.newByteChannel(
            marker,
            setOf<OpenOption>(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
        ).use { channel ->
            val buffer = ByteBuffer.allocate(FINGERPRINT_LENGTH + 1)
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) {
                cancellation.check()
            }
            if (buffer.position() != FINGERPRINT_LENGTH) {
                throw ModelArtifactVerificationException("reason=marker")
            }
            buffer.flip()
            val bytes = ByteArray(FINGERPRINT_LENGTH)
            buffer.get(bytes)
            if (String(bytes, StandardCharsets.US_ASCII) != manifest.contentFingerprint) {
                throw ModelArtifactVerificationException("reason=marker")
            }
        }
    }

    private inline fun verifyMetadata(operation: String, block: () -> Unit) {
        try {
            block()
        } catch (_: CancellationException) {
            throw SanitizedVerificationCancellation()
        } catch (failure: ModelArtifactVerificationException) {
            throw ModelArtifactVerificationException(failure.safeDetail)
        } catch (failure: Throwable) {
            if (failure.isFatalModelFailure()) throw failure
            throw ModelArtifactVerificationException("operation=$operation type=${failure.safeType()}")
        }
    }

    internal fun copyAndVerify(
        file: ModelArtifactFile,
        input: InputStream,
        output: OutputStream?,
        cancellation: CopyCancellationCheck = CopyCancellationCheck.NONE,
        buffer: ByteArray = ByteArray(bufferSize),
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        var byteCount = 0L
        try {
            while (true) {
                cancellation.check()
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                byteCount += read
                if (byteCount > file.sizeBytes) {
                    throw reasonFailure(file.role, "size")
                }
                digest.update(buffer, 0, read)
                output?.write(buffer, 0, read)
            }
            cancellation.check()
        } catch (_: SanitizedVerificationCancellation) {
            throw SanitizedVerificationCancellation()
        } catch (_: CancellationException) {
            throw SanitizedVerificationCancellation()
        } catch (failure: ModelArtifactVerificationException) {
            throw ModelArtifactVerificationException(failure.safeDetail)
        } catch (failure: Error) {
            if (failure.isFatalModelFailure()) throw failure
            throw ModelArtifactVerificationException(
                "role=${file.role.safeName()} type=${failure.safeType()}",
            )
        } catch (failure: Throwable) {
            throw ModelArtifactVerificationException(
                "role=${file.role.safeName()} type=${failure.safeType()}",
            )
        }

        if (byteCount != file.sizeBytes) {
            throw reasonFailure(file.role, "size")
        }
        val expected = hexToBytes(file.sha256)
        if (!MessageDigest.isEqual(expected, digest.digest())) {
            throw reasonFailure(file.role, "digest")
        }
    }

    private fun verifySourceFile(
        file: ModelArtifactFile,
        source: ModelArtifactSource,
        cancellation: CopyCancellationCheck,
        buffer: ByteArray,
    ) {
        try {
            cancellation.check()
            source.open(file.relativePath).use { input ->
                copyAndVerify(file, input, output = null, cancellation, buffer)
            }
        } catch (_: SanitizedVerificationCancellation) {
            throw SanitizedVerificationCancellation()
        } catch (_: CancellationException) {
            throw SanitizedVerificationCancellation()
        } catch (failure: ModelArtifactVerificationException) {
            throw ModelArtifactVerificationException(failure.safeDetail)
        } catch (failure: Error) {
            if (failure.isFatalModelFailure()) throw failure
            throw ModelArtifactVerificationException(
                "role=${file.role.safeName()} type=${failure.safeType()}",
            )
        } catch (failure: Throwable) {
            throw ModelArtifactVerificationException(
                "role=${file.role.safeName()} type=${failure.safeType()}",
            )
        }
    }

    private fun reasonFailure(role: ModelFileRole, reason: String) =
        ModelArtifactVerificationException(
            "role=${role.safeName()} reason=$reason",
        )

    private class SanitizedVerificationCancellation :
        CancellationException("model verification cancelled")

    private companion object {
        const val MAX_BUFFER_SIZE = 64 * 1024
        const val FINGERPRINT_LENGTH = 64
    }
}

internal const val MODEL_COMPLETION_MARKER = ".install-complete"

internal fun ModelFileRole.safeName(): String = name.lowercase()

internal fun Throwable.safeType(): String =
    this::class.java.simpleName.takeIf { it.matches(Regex("[A-Za-z0-9_$]{1,128}")) }
        ?: "Throwable"

internal fun Throwable.isFatalModelFailure(): Boolean =
    this is VirtualMachineError || this is ThreadDeath || this is LinkageError

private fun hexToBytes(value: String): ByteArray = ByteArray(value.length / 2) { index ->
    value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
}
