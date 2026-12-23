// SPDX-License-Identifier: Apache-2.0
// ADB key storage and encoding adapted from RikkaApps/Shizuku v13.6.0, AdbKey.kt.
package io.github.ninbyo02.lami.sva.adb

import android.annotation.SuppressLint
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.security.spec.RSAPublicKeySpec
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.conscrypt.Conscrypt

internal class AdbIdentity private constructor(privateKey: RSAPrivateCrtKey) {
    private val publicKey = KeyFactory.getInstance("RSA").generatePublic(
        RSAPublicKeySpec(privateKey.modulus, privateKey.publicExponent),
    ) as RSAPublicKey

    val adbPublicKey: ByteArray = encodePublicKey(publicKey)

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    val tlsContext: SSLContext = SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()).apply {
        val subject = X500Name("CN=LAMI DSP")
        val certificate = JcaX509v3CertificateBuilder(
            subject, BigInteger.ONE, Date(0), Date(4_102_444_800_000L), subject, publicKey,
        ).build(JcaContentSignerBuilder("SHA256withRSA").build(privateKey))
        val x509 = CertificateFactory.getInstance("X.509").generateCertificate(
            ByteArrayInputStream(certificate.encoded),
        ) as X509Certificate
        val keyManager = object : X509ExtendedKeyManager() {
            override fun chooseClientAlias(types: Array<out String>, issuers: Array<out Principal>?, socket: Socket?) =
                if (types.any { it == "RSA" }) "lami" else null

            override fun chooseEngineClientAlias(types: Array<out String>, issuers: Array<out Principal>?, engine: SSLEngine?) =
                chooseClientAlias(types, issuers, null)

            override fun getClientAliases(type: String?, issuers: Array<out Principal>?) =
                if (type == "RSA") arrayOf("lami") else null

            override fun getServerAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
            override fun getCertificateChain(alias: String?) = if (alias == "lami") arrayOf(x509) else null
            override fun getPrivateKey(alias: String?): PrivateKey? = if (alias == "lami") privateKey else null
        }
        // adbd uses a self-signed TLS certificate. This context is private to the
        // loopback ADB client, and the pairing protocol authenticates the code.
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        init(arrayOf(keyManager), arrayOf(trustManager), SecureRandom())
    }

    companion object {
        private const val PREFERENCES = "sva_local_adb"
        private const val ENCRYPTED_KEY = "encrypted_private_key"
        private const val PAIRED = "paired"
        private const val KEY_ALIAS = "lami_sva_adb_encryption"
        private val lock = Any()

        fun paired(context: Context): Boolean = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(PAIRED, false)

        fun markPaired(context: Context) {
            check(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(PAIRED, true).commit())
        }

        fun load(context: Context, allowCreate: Boolean): AdbIdentity = synchronized(lock) {
            val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            val encrypted = preferences.getString(ENCRYPTED_KEY, null)
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val encryptionKey = (store.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
                check(allowCreate) { "ADB pairing key is unavailable" }
                KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                    init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build())
                }.generateKey()
            }
            val existing = encrypted?.let { encoded ->
                runCatching {
                    val bytes = Base64.decode(encoded, Base64.NO_WRAP)
                    require(bytes.size > 28)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, encryptionKey, GCMParameterSpec(128, bytes, 0, 12))
                    val plaintext = cipher.doFinal(bytes, 12, bytes.size - 12)
                    try {
                        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(plaintext)) as RSAPrivateCrtKey
                    } finally {
                        plaintext.fill(0)
                    }
                }.getOrNull()
            }
            val privateKey = existing ?: run {
                check(allowCreate) { "ADB pairing key is unavailable" }
                val generated = KeyPairGenerator.getInstance("RSA").apply {
                    initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
                }.generateKeyPair().private as RSAPrivateCrtKey
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, encryptionKey)
                val plaintext = generated.encoded
                val ciphertext = try { cipher.iv + cipher.doFinal(plaintext) } finally { plaintext.fill(0) }
                check(cipher.iv.size == 12)
                check(preferences.edit().putString(ENCRYPTED_KEY, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                    .putBoolean(PAIRED, false).commit())
                generated
            }
            AdbIdentity(privateKey)
        }

        private fun encodePublicKey(key: RSAPublicKey): ByteArray {
            // Android's 524-byte little-endian RSAPublicKey, with Montgomery parameters.
            val modulus = key.modulus
            val radix = BigInteger.ONE.shiftLeft(32)
            val rr = BigInteger.ONE.shiftLeft(4096).mod(modulus)
            val buffer = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
            buffer.putInt(64)
            buffer.putInt(modulus.mod(radix).modInverse(radix).negate().toInt())
            for (i in 0 until 64) buffer.putInt(modulus.shiftRight(32 * i).toInt())
            for (i in 0 until 64) buffer.putInt(rr.shiftRight(32 * i).toInt())
            buffer.putInt(key.publicExponent.toInt())
            return Base64.encode(buffer.array(), Base64.NO_WRAP) + " LAMI-DSP\u0000".toByteArray(Charsets.US_ASCII)
        }
    }
}
