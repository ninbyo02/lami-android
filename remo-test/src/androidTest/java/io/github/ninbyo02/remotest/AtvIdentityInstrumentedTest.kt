package io.github.ninbyo02.remotest

import androidx.test.ext.junit.runners.AndroidJUnit4
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import io.github.ninbyo02.lami.infrared.atv.AtvIdentityStore
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Date
import java.util.UUID
import javax.crypto.Cipher
import javax.security.auth.x500.X500Principal
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Only app-owned Android Keystore fixtures. No TV connection, pairing UI, or microphone. */
@RunWith(AndroidJUnit4::class)
class AtvIdentityInstrumentedTest {
    @Test
    fun installationIdentityIsNonExportableReusableAndHasAUniqueCertificateSubject() {
        val firstAlias = "qa.atv.identity." + UUID.randomUUID()
        val secondAlias = "qa.atv.identity." + UUID.randomUUID()
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        fun store(alias: String) = AtvIdentityStore::class.java.getDeclaredConstructor(String::class.java)
            .apply { isAccessible = true }.newInstance(alias)
        try {
            assertFalse(keystore.containsAlias(firstAlias))
            val first = store(firstAlias).get()
            val reused = store(firstAlias).get()
            val other = store(secondAlias).get()
            assertNull("The private key was exportable.", first.privateKey.encoded)
            assertArrayEquals(first.certificate.encoded, reused.certificate.encoded)
            assertEquals(2048, (first.certificate.publicKey as RSAPublicKey).modulus.bitLength())
            first.certificate.verify(first.certificate.publicKey)
            assertTrue(first.certificate.subjectX500Principal.name.startsWith("CN=LAMI-"))
            assertNotEquals(first.certificate.subjectX500Principal, other.certificate.subjectX500Principal)
            assertFalse(first.toString().contains("PRIVATE KEY"))

            val information = keyInfo(first.privateKey)
            assertEquals(KeyProperties.PURPOSE_SIGN, information.purposes)
            assertTrue(information.digests.contains(KeyProperties.DIGEST_NONE))
            assertTrue(information.signaturePaddings.contains(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1))
            assertTrue(information.encryptionPaddings.contains(KeyProperties.ENCRYPTION_PADDING_NONE))
            verifyTlsRawSigning(first.privateKey, first.certificate.publicKey as RSAPublicKey)
        } finally {
            if (keystore.containsAlias(firstAlias)) keystore.deleteEntry(firstAlias)
            if (keystore.containsAlias(secondAlias)) keystore.deleteEntry(secondAlias)
        }
    }

    @Test
    fun legacyIdentityWithoutDigestNoneCannotPerformTheRawSigningUsedByTls() {
        val alias = "qa.atv.identity.legacy." + UUID.randomUUID()
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            val configuration = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                .setCertificateSubject(X500Principal("CN=LAMI-QA-" + UUID.randomUUID()))
                .setCertificateSerialNumber(BigInteger.ONE)
                .setCertificateNotBefore(Date(0))
                .setCertificateNotAfter(Date(System.currentTimeMillis() + 86_400_000L))
                .setUserAuthenticationRequired(false)
                .build()
            val pair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
                .apply { initialize(configuration) }.generateKeyPair()
            assertFalse(keyInfo(pair.private).digests.contains(KeyProperties.DIGEST_NONE))

            // This is the important distinction from merely verifying a generated certificate:
            // its SHA256 signature is valid, while a TLS transcript's already-computed digest
            // cannot be signed by a key lacking the NONE authorization.
            val certificate = keystore.getCertificate(alias)
            (certificate as java.security.cert.X509Certificate).verify(pair.public)
            val probe = MessageDigest.getInstance("SHA-256").digest("LAMI TLS authorization fixture".toByteArray())
            assertRawOperationRejected {
                Signature.getInstance("NONEwithRSA").apply { initSign(pair.private); update(probe) }.sign()
            }
            assertRawOperationRejected {
                Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.ENCRYPT_MODE, pair.private) }.doFinal(probe)
            }
        } finally {
            if (keystore.containsAlias(alias)) keystore.deleteEntry(alias)
        }
    }

    private fun keyInfo(key: PrivateKey): KeyInfo =
        KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
            .getKeySpec(key, KeyInfo::class.java)

    private fun verifyTlsRawSigning(privateKey: PrivateKey, publicKey: RSAPublicKey) {
        val digest = MessageDigest.getInstance("SHA-256").digest("LAMI TLS raw signing fixture".toByteArray())
        val digestInfoPrefix = byteArrayOf(0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, 0x86.toByte(),
            0x48, 0x01, 0x65, 0x03, 0x04, 0x02, 0x01, 0x05, 0x00, 0x04, 0x20)
        val digestInfo = digestInfoPrefix + digest

        // Older stacks delegate through Signature.NONEwithRSA.
        val signature = Signature.getInstance("NONEwithRSA").apply {
            initSign(privateKey); update(digestInfo)
        }.sign()
        assertTrue(Signature.getInstance("NONEwithRSA").apply {
            initVerify(publicKey); update(digestInfo)
        }.verify(signature))

        // Current Conscrypt delegates PKCS#1 via private-key Cipher.ENCRYPT_MODE. AOSP maps
        // this operation to raw SIGN with PKCS#1 signature padding and DIGEST_NONE.
        val pkcs1 = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply {
            init(Cipher.ENCRYPT_MODE, privateKey)
        }.doFinal(digestInfo)
        assertArrayEquals(digestInfo, Cipher.getInstance("RSA/ECB/PKCS1Padding").apply {
            init(Cipher.DECRYPT_MODE, publicKey)
        }.doFinal(pkcs1))

        // Conscrypt's software-encoded RSA-PSS path uses NoPadding. The synthetic, modulus-sized
        // block starts at zero, so it is below the modulus and tests the exact raw RSA operation.
        val block = ByteArray((publicKey.modulus.bitLength() + 7) / 8)
        digest.copyInto(block, block.size - digest.size)
        val raw = Cipher.getInstance("RSA/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, privateKey)
        }.doFinal(block)
        assertArrayEquals(block, Cipher.getInstance("RSA/ECB/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, publicKey)
        }.doFinal(raw))
    }

    private inline fun assertRawOperationRejected(operation: () -> Unit) {
        try {
            operation()
            fail("A legacy key unexpectedly authorized raw TLS signing.")
        } catch (expected: java.security.GeneralSecurityException) {
            // Android versions wrap the Keymaster error at init or doFinal; no secret is logged.
        }
    }
}
