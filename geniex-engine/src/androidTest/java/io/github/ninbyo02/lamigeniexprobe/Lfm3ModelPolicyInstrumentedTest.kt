package io.github.ninbyo02.lamigeniexprobe

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Lfm3ModelPolicyInstrumentedTest {
    @Test fun anInPlaceWriteWithRestoredMtimeInvalidatesAndroidsCachedVerification() = runBlocking {
        val cacheDir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val directory = Files.createTempDirectory(cacheDir.toPath(), "lfm3-").toFile()
        try {
            val model = directory.resolve(Lfm3ModelPolicy.REFERENCE_NAME)
            val valid = "a small valid model".encodeToByteArray()
            val digest = MessageDigest.getInstance("SHA-256").digest(valid).joinToString("") { "%02x".format(it) }
            val policy = Lfm3ModelPolicy(valid.size.toLong(), digest)
            val candidates = listOf(model)
            model.writeBytes(valid)
            Files.setLastModifiedTime(model.toPath(), FileTime.fromMillis(1_700_000_000_000))
            val originalModifiedAt = Files.getLastModifiedTime(model.toPath())

            // Allow Android storage's change timestamp to settle before validation.
            delay(1_100)
            val verified = checkNotNull(policy.findModel(candidates))
            assertTrue(verified.version.stableForReuse)
            model.writeBytes(valid.clone().apply { this[0] = 0 })
            Files.setLastModifiedTime(model.toPath(), originalModifiedAt)

            assertEquals(originalModifiedAt, Files.getLastModifiedTime(model.toPath()))
            assertFalse(verified.isCurrent())
            assertNull(policy.findModel(candidates))
        } finally {
            directory.deleteRecursively()
        }
    }
}
