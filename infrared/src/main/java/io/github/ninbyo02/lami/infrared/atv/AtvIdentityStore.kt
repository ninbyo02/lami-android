package io.github.ninbyo02.lami.infrared.atv

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import java.util.UUID
import javax.security.auth.x500.X500Principal

/** The private key is held by Android Keystore and is never written to a settings/export file. */
data class AtvClientIdentity(val privateKey: PrivateKey, val certificate: X509Certificate) {
    override fun toString() = "AtvClientIdentity(privateKey=AndroidKeystore)"
}

/**
 * Reuses one non-exportable installation identity; replacing it would invalidate TV pairings.
 * TLS raw-signing requirements:
 * https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder#setDigests(java.lang.String...)
 * https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/keystore/java/android/security/keystore2/AndroidKeyStoreRSACipherSpi.java
 */
class AtvIdentityStore internal constructor(private val alias: String) {
    // v1 omitted the raw-signing authorizations required by Conscrypt. Keystore authorizations
    // cannot be extended in place, so use a new alias and retain every old identity unchanged.
    // Existing TVs must explicitly pair with this v2 identity; never delete a key on an error.
    constructor(context: Context) : this("lami.android_tv.remote.v2." + context.applicationContext.packageName)

    @Throws(IOException::class)
    fun get(): AtvClientIdentity = synchronized(IDENTITY_LOCK) {
        try {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!store.containsAlias(alias)) {
                val now = System.currentTimeMillis()
                val configuration = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setKeySize(2048)
                    // Conscrypt hashes the TLS transcript itself, then delegates raw RSA to
                    // Android Keystore. SHA256withRSA alone does not authorize that operation.
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                    // Its RSA-PSS path can provide a fully encoded block via RSA/ECB/NoPadding.
                    // AOSP maps private-key ENCRYPT_MODE to PURPOSE_SIGN, not PURPOSE_DECRYPT.
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    // TVs can replace an earlier pairing when another cert has the same subject.
                    .setCertificateSubject(X500Principal("CN=LAMI-" + UUID.randomUUID().toString()))
                    .setCertificateSerialNumber(BigInteger(128, SecureRandom()).add(BigInteger.ONE))
                    .setCertificateNotBefore(Date(now - ONE_DAY_MILLIS))
                    .setCertificateNotAfter(Date(now + THIRTY_YEARS_MILLIS))
                    .setUserAuthenticationRequired(false)
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
                    .apply { initialize(configuration) }.generateKeyPair()
            }
            val privateKey = store.getKey(alias, null) as? PrivateKey ?: throw IOException()
            val certificate = store.getCertificate(alias) as? X509Certificate ?: throw IOException()
            certificate.verify(certificate.publicKey)
            AtvClientIdentity(privateKey, certificate)
        } catch (_: Exception) {
            // Do not destroy/regenerate an existing identity after a provider/storage error.
            throw IOException("Android TV用の認証鍵を利用できません。端末のロック解除状態と保存領域を確認してください。")
        }
    }

    private companion object {
        val IDENTITY_LOCK = Any()
        const val ONE_DAY_MILLIS = 86_400_000L
        const val THIRTY_YEARS_MILLIS = 30L * 365 * ONE_DAY_MILLIS
    }
}
