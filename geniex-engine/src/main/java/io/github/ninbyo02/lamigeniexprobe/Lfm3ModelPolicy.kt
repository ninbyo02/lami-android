package io.github.ninbyo02.lamigeniexprobe

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class ComputeTarget(val value: String) {
    CPU("cpu"), GPU("gpu"), NPU("npu"), HYBRID("hybrid"),
}

internal class Lfm3ModelPolicy(
    private val expectedSize: Long,
    private val expectedSha256: String,
    private val readVersion: (File, FileDescriptor?) -> FileVersion? = ::readAndroidModelVersion,
) {
    internal data class FileVersion(
        val device: Long,
        val inode: Long,
        val size: Long,
        val modifiedAt: FileTime,
        val changedAt: FileTime,
    ) {
        // A write can share a ctime tick with a recent validation on Android storage.
        val stableForReuse: Boolean
            get() = System.currentTimeMillis() - changedAt.toMillis() >= 1_000
    }

    internal class VerifiedModel(
        val file: File,
        val version: FileVersion,
        private val currentVersion: () -> FileVersion?,
    ) {
        fun isCurrent(): Boolean = currentVersion() == version
    }

    private data class Verification(val version: FileVersion, val matches: Boolean)
    private val verifications = ConcurrentHashMap<File, Verification>()

    suspend fun findModel(context: Context, checkStopped: () -> Unit = {}): VerifiedModel? {
        val externalModel = context.getExternalFilesDir(null)?.resolve(REFERENCE_NAME)
        return findModel(listOfNotNull(internalModel(context), externalModel), checkStopped)
    }

    suspend fun findModel(candidates: List<File>, checkStopped: () -> Unit = {}): VerifiedModel? {
        val context = currentCoroutineContext()
        for (model in candidates) {
            context.ensureActive()
            checkStopped()
            verifyCandidate(model, checkStopped)?.let { return it }
        }
        return null
    }

    private fun currentVersion(model: File): FileVersion? =
        if (model.canRead()) readVersion(model, null) else null

    private suspend fun verifyCandidate(model: File, checkStopped: () -> Unit): VerifiedModel? {
        val version = currentVersion(model) ?: return null
        if (version.size != expectedSize) return null
        val cached = verifications[model]?.takeIf { it.version == version }
        val matches = cached?.matches ?: run {
            val cacheable = version.stableForReuse
            val verified = try {
                model.inputStream().use { input ->
                    // Check both the opened file and its path so an atomic replacement cannot inherit this result.
                    if (readVersion(model, input.fd) != version) return null
                    val valid = matchesContent(input, checkStopped)
                    if (readVersion(model, input.fd) != version || currentVersion(model) != version) return null
                    valid
                }
            } catch (_: IOException) {
                return null
            } catch (_: SecurityException) {
                return null
            }
            if (cacheable) verifications[model] = Verification(version, verified)
            verified
        }
        return if (matches) VerifiedModel(model, version) { currentVersion(model) } else null
    }

    suspend fun importModel(model: File, source: InputStream) {
        val directory = checkNotNull(model.parentFile)
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create the model directory" }
        val temporary = File.createTempFile("import-", ".gguf", directory)
        try {
            temporary.outputStream().use { target ->
                require(matchesContent(source, copy = target::write)) {
                    "The GGUF does not match the supported LFM3 model"
                }
            }
            currentCoroutineContext().ensureActive()
            check(temporary.renameTo(model)) { "Cannot install the validated model" }
        } finally {
            temporary.delete()
        }
    }

    private suspend fun matchesContent(
        source: InputStream,
        checkStopped: () -> Unit = {},
        copy: (ByteArray, Int, Int) -> Unit = { _, _, _ -> },
    ): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1024 * 1024)
        var total = 0L
        val context = currentCoroutineContext()
        while (true) {
            context.ensureActive()
            checkStopped()
            val read = source.read(buffer)
            if (read < 0) break
            total += read
            if (total > expectedSize) return false
            digest.update(buffer, 0, read)
            copy(buffer, 0, read)
        }
        return total == expectedSize && digest.digest().joinToString("") { "%02x".format(it) } == expectedSha256
    }

    companion object {
        const val REFERENCE_NAME = "LFM3-1.7B-QAD-Q4_0.gguf"
        private const val REFERENCE_SIZE = 1_049_615_680L
        private const val REFERENCE_SHA256 = "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452"

        val reference = Lfm3ModelPolicy(REFERENCE_SIZE, REFERENCE_SHA256)

        fun internalModel(context: Context): File = context.filesDir.resolve("models/$REFERENCE_NAME")
    }
}

private fun readAndroidModelVersion(file: File, descriptor: FileDescriptor?): Lfm3ModelPolicy.FileVersion? {
    val stat = try {
        if (descriptor == null) Os.stat(file.path) else Os.fstat(descriptor)
    } catch (_: ErrnoException) {
        return null
    }
    if (!OsConstants.S_ISREG(stat.st_mode)) return null
    return Lfm3ModelPolicy.FileVersion(
        device = stat.st_dev,
        inode = stat.st_ino,
        size = stat.st_size,
        modifiedAt = FileTime.from(Instant.ofEpochSecond(stat.st_mtim.tv_sec, stat.st_mtim.tv_nsec)),
        changedAt = FileTime.from(Instant.ofEpochSecond(stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec)),
    )
}
