package io.github.ninbyo02.lamigeniexprobe

import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Lfm3ModelPolicyTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var internalModel: File
    private lateinit var externalModel: File
    private val candidates get() = listOf(internalModel, externalModel)
    private var descriptorChecks = 0
    private val policy = Lfm3ModelPolicy(VALID.size.toLong(), digest(VALID), ::readVersion)

    @Before fun setUp() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("unix"))
        internalModel = temporary.newFolder("internal").resolve(Lfm3ModelPolicy.REFERENCE_NAME)
        externalModel = temporary.newFolder("external").resolve(Lfm3ModelPolicy.REFERENCE_NAME)
    }

    @Test fun sameSizeCorruptionIsNeverSelected() = runTest {
        internalModel.writeBytes(CORRUPT)
        assertEquals(VALID.size.toLong(), internalModel.length())
        assertNull(policy.findModel(candidates))
        assertTrue(descriptorChecks > 0)
    }

    @Test fun picksTheFirstValidCandidateAndCachesUnchangedResults() = runTest {
        internalModel.writeBytes(CORRUPT)
        externalModel.writeBytes(VALID)
        assertEquals(externalModel, policy.findModel(candidates)?.file)
        val checksAfterFirstResolution = descriptorChecks

        assertEquals(externalModel, policy.findModel(candidates)?.file)
        assertEquals(checksAfterFirstResolution, descriptorChecks)

        replace(internalModel, VALID)
        assertEquals(internalModel, policy.findModel(candidates)?.file)
    }

    @Test fun replacementWithTheSameSizeAndMtimeInvalidatesTheVerifiedModel() = runTest {
        internalModel.writeBytes(VALID)
        val verified = checkNotNull(policy.findModel(candidates))
        val originalModifiedAt = Files.getLastModifiedTime(internalModel.toPath())
        replace(internalModel, CORRUPT, originalModifiedAt)

        assertEquals(VALID.size.toLong(), internalModel.length())
        assertEquals(originalModifiedAt, Files.getLastModifiedTime(internalModel.toPath()))
        assertFalse(verified.isCurrent())
        assertNull(policy.findModel(candidates))
    }

    @Test fun aChangedFileIsRecheckedAndAValidImportRecoversReadiness() = runTest {
        internalModel.writeBytes(VALID)
        val verified = checkNotNull(policy.findModel(candidates))
        internalModel.writeBytes(CORRUPT)
        Files.setLastModifiedTime(internalModel.toPath(), FileTime.fromMillis(10_000))

        assertFalse(verified.isCurrent())
        assertNull(policy.findModel(candidates))
        policy.importModel(internalModel, VALID.inputStream())

        val recovered = checkNotNull(policy.findModel(candidates))
        assertEquals(internalModel, recovered.file)
        assertTrue(recovered.isCurrent())
    }

    private fun replace(file: File, content: ByteArray, modifiedAt: FileTime? = null) {
        val replacement = temporary.newFile()
        replacement.writeBytes(content)
        modifiedAt?.let { Files.setLastModifiedTime(replacement.toPath(), it) }
        Files.move(replacement.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun readVersion(file: File, descriptor: FileDescriptor?): Lfm3ModelPolicy.FileVersion? {
        if (descriptor != null) descriptorChecks++
        val attributes = try {
            Files.readAttributes(file.toPath(), "unix:dev,ino,size,lastModifiedTime,ctime")
        } catch (_: IOException) {
            return null
        }
        val changedAt = attributes["ctime"] as FileTime
        return Lfm3ModelPolicy.FileVersion(
            device = attributes["dev"] as Long,
            inode = attributes["ino"] as Long,
            size = attributes["size"] as Long,
            modifiedAt = attributes["lastModifiedTime"] as FileTime,
            // Represent a settled timestamp so cache behavior is exercised without a delay.
            changedAt = FileTime.from(changedAt.toInstant().minusSeconds(2)),
        )
    }

    private companion object {
        val VALID = "a small valid model".encodeToByteArray()
        val CORRUPT = VALID.clone().apply { this[0] = 0 }

        fun digest(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
