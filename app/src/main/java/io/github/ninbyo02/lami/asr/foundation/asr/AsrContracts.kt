package io.github.ninbyo02.lami.asr.foundation.asr

import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.model.CopyCancellationCheck
import io.github.ninbyo02.lami.asr.foundation.model.ModelArtifactManifest
import io.github.ninbyo02.lami.asr.foundation.model.ModelArtifactVerificationException
import io.github.ninbyo02.lami.asr.foundation.model.ModelArtifactVerifier
import io.github.ninbyo02.lami.asr.foundation.model.ModelFileRole
import io.github.ninbyo02.lami.asr.foundation.model.ModelInstallationException
import io.github.ninbyo02.lami.asr.foundation.model.isFatalModelFailure
import io.github.ninbyo02.lami.asr.foundation.model.safeType
import io.github.ninbyo02.lami.asr.foundation.transcript.TranscriptRevision
import io.github.ninbyo02.lami.asr.foundation.transcript.TranscriptStage
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CancellationException

interface AsrEngine : AutoCloseable {
    /** Opens an independent session. Calling this after [close] must fail. */
    suspend fun open(model: VerifiedModel): AsrSession

    /** Idempotent. Existing sessions remain owned by their caller and must be closed separately. */
    override fun close()
}

/**
 * Single-owner session; implementations need not be thread-safe. Calls are serialized by the
 * coordinator. [cancel] and [close] are idempotent terminal operations. After cancel, close, or
 * successful [finish], both [accept] and [finish] must fail.
 */
interface AsrSession : AutoCloseable {
    suspend fun accept(frame: Pcm16Frame): List<AsrEvent>

    suspend fun finish(): AsrResult

    fun cancel()

    override fun close()
}

sealed interface AsrEvent {
    data class Partial(val text: String) : AsrEvent

    data class Endpoint(val finalText: String) : AsrEvent
}

data class AsrResult(
    val finalText: String,
    val transcript: TranscriptRevision? = null,
) {
    init {
        require(transcript == null || transcript.text == finalText) {
            "ASR result text does not match transcript"
        }
        require(
            transcript == null ||
                transcript.stage == TranscriptStage.FINAL ||
                transcript.stage == TranscriptStage.COMMITTED,
        ) {
            "ASR result cannot contain a partial transcript"
        }
    }
}

class VerifiedModel private constructor(
    val id: String,
    val version: String,
    private val root: Path,
    val contentFingerprint: String,
    filesByRole: Map<ModelFileRole, VerifiedModelFile>,
) {
    private val filesByRole: Map<ModelFileRole, VerifiedModelFile> =
        Collections.unmodifiableMap(filesByRole.toMap())

    fun fileFor(role: ModelFileRole): Path {
        val file = checkNotNull(filesByRole[role]) { "verified model role is missing" }
        val resolved = root.resolve(file.relativePath).normalize()
        check(resolved.startsWith(root)) { "verified model path escaped root" }
        return resolved
    }

    override fun toString(): String =
        "VerifiedModel(id=$id, version=$version, contentFingerprint=$contentFingerprint)"

    internal companion object {
        fun fromVerifiedInstallation(
            manifest: ModelArtifactManifest,
            root: Path,
            verifier: ModelArtifactVerifier = ModelArtifactVerifier(),
            cancellation: CopyCancellationCheck = CopyCancellationCheck.NONE,
        ): VerifiedModel {
            manifest.requireInstallable()
            val normalizedRoot = root.toAbsolutePath().normalize()
            try {
                verifier.verifyInstallation(manifest, normalizedRoot, cancellation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ModelArtifactVerificationException) {
                cancellation.check()
                throw ModelInstallationException(
                    "model installation failed: ${failure.safeDetail}",
                )
            } catch (failure: Throwable) {
                if (failure.isFatalModelFailure()) throw failure
                throw ModelInstallationException(
                    "model installation failed: operation=verify-installation type=${failure.safeType()}",
                )
            }

            val verifiedFiles = manifest.filesByRole.mapValues { (_, file) ->
                VerifiedModelFile(
                    relativePath = file.relativePath,
                    sizeBytes = file.sizeBytes,
                    sha256 = file.sha256,
                )
            }
            return VerifiedModel(
                id = manifest.id,
                version = manifest.version,
                root = normalizedRoot,
                contentFingerprint = manifest.contentFingerprint,
                filesByRole = verifiedFiles,
            )
        }
    }
}

internal class VerifiedModelFile(
    val relativePath: String,
    val sizeBytes: Long,
    val sha256: String,
)
