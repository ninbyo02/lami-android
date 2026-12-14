package io.github.ninbyo02.lami.sesame

import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class AndroidSesameConfigStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun config() = SesameConfig(
        name = "玄関",
        deviceId = "12345678-1234-1234-1234-123456789ABC",
        apiKey = "unit-test-api-key",
        secretKey = "00112233445566778899aabbccddeeff",
        revision = "test-revision",
    )

    /** Real authenticated encryption in the test; AndroidKeyStore hardware itself needs a device. */
    private class TestCipher : SesameSecretCipher {
        private val key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
        override fun encrypt(plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            return cipher.iv + cipher.doFinal(plain)
        }
        override fun decrypt(encrypted: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
            return cipher.doFinal(encrypted, 12, encrypted.size - 12)
        }
    }

    @Test fun storesOnlyCiphertextAndReadsTheSameRegistration() {
        val directory = temporary.newFolder()
        val store = AndroidSesameConfigStore(directory, TestCipher())
        assertNull(store.load())
        store.save(config())
        val bytes = File(directory, "registration.bin").readBytes()
        val raw = bytes.toString(Charsets.ISO_8859_1)
        assertFalse(raw.contains(config().apiKey))
        assertFalse(raw.contains(config().secretKey))
        assertFalse(raw.contains(config().deviceId))
        val loaded = store.load()!!
        assertEquals(config().apiKey, loaded.apiKey)
        assertEquals(config().secretKey, loaded.secretKey)
        assertEquals(config().registration(), loaded.registration())
        store.save(config())
        assertFalse(bytes.contentEquals(File(directory, "registration.bin").readBytes()))
    }

    @Test fun tamperingFailsClosedAndPreservesUnreadableFileForExplicitRemoval() {
        val directory = temporary.newFolder()
        val store = AndroidSesameConfigStore(directory, TestCipher())
        store.save(config())
        val file = File(directory, "registration.bin")
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        try {
            store.load()
            fail("Tampered credentials must not become usable or silently reset.")
        } catch (expected: SesameStorageException) {
            assertFalse(expected.message.orEmpty().contains(config().secretKey))
            assertTrue(bytes.contentEquals(file.readBytes()))
        }
        store.clear()
        assertNull(store.load())
    }

    @Test fun missingKeystoreKeyDoesNotOverwriteTheExistingCiphertext() {
        val directory = temporary.newFolder()
        AndroidSesameConfigStore(directory, TestCipher()).save(config())
        val original = File(directory, "registration.bin").readBytes()
        val unavailable = object : SesameSecretCipher {
            override fun encrypt(plain: ByteArray): ByteArray = error("test-keystore-unavailable")
            override fun decrypt(encrypted: ByteArray): ByteArray = error("test-keystore-unavailable")
        }
        val store = AndroidSesameConfigStore(directory, unavailable)
        assertThrows(SesameStorageException::class.java) { store.load() }
        assertThrows(SesameStorageException::class.java) { store.save(config()) }
        assertTrue(original.contentEquals(File(directory, "registration.bin").readBytes()))
    }

    @Test fun readOnlyRegistrationDoesNotNeedADeviceSecret() {
        val store = AndroidSesameConfigStore(temporary.newFolder(), TestCipher())
        val config = config()
        store.save(SesameConfig(config.name, config.deviceId, config.apiKey))
        assertFalse(store.load()!!.registration().canOperate)
    }
}
