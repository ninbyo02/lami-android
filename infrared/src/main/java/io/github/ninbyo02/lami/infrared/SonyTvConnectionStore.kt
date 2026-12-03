package io.github.ninbyo02.lami.infrared

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Device-ID-specific credentials, encrypted with an app-owned Android Keystore AES-GCM key.
 * This private preference file is unrelated to InfraredRemoteJson and is never exported.
 */
class SonyTvConnectionStore internal constructor(
    private val preferences: SharedPreferences,
    private val cipher: SonyTvCredentialCipher,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        AesGcmSonyTvCredentialCipher(::sonyTvConnectionKey),
    )

    @Throws(IOException::class)
    fun get(deviceId: String): SonyTvConnection? = synchronized(preferences) {
        val key = preferenceKey(deviceId)
        try {
            val encrypted = preferences.getString(key, null) ?: return@synchronized null
            val plain = cipher.decrypt(encrypted, deviceId)
            require(plain.toByteArray(Charsets.UTF_8).size <= MAX_STORED_BYTES)
            val tokenizer = JSONTokener(plain)
            val root = tokenizer.nextValue()
            require(root is JSONObject && tokenizer.nextClean() == '\u0000')
            require(root.opt("version") == 1 && root.opt("host") is String && root.opt("preSharedKey") is String)
            SonyTvConnection(root.getString("host"), root.getString("preSharedKey"))
        } catch (_: Exception) {
            throw IOException("保存したTV接続設定を読み取れません。TVのIPアドレスと事前共有キーを設定し直してください。")
        }
    }

    @Throws(IOException::class)
    fun save(deviceId: String, connection: SonyTvConnection) = synchronized(preferences) {
        val key = preferenceKey(deviceId)
        val encrypted = try {
            val plain = JSONObject().put("version", 1).put("host", sonyTvOrigin(connection.host).toASCIIString())
                .put("preSharedKey", connection.preSharedKey).toString()
            cipher.encrypt(plain, deviceId)
        } catch (_: Exception) {
            throw IOException("TV接続設定を暗号化できませんでした。設定は保存していません。")
        }
        if (!preferences.edit().putString(key, encrypted).commit()) {
            throw IOException("TV接続設定を保存できませんでした。端末の空き容量などを確認してください。")
        }
    }

    @Throws(IOException::class)
    fun remove(deviceId: String) = synchronized(preferences) {
        if (!preferences.edit().remove(preferenceKey(deviceId)).commit()) {
            throw IOException("TV接続設定を削除できませんでした。")
        }
    }

    private fun preferenceKey(deviceId: String): String {
        require(deviceId.isNotBlank()) { "機器IDが空です。" }
        val digest = MessageDigest.getInstance("SHA-256").digest(deviceId.toByteArray(Charsets.UTF_8))
        return "tv_" + digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    companion object {
        internal const val PREFERENCES_NAME = "lami_sony_tv_connections"
        internal const val MAX_STORED_BYTES = 8 * 1024
    }
}

internal interface SonyTvCredentialCipher {
    fun encrypt(plain: String, deviceId: String): String
    fun decrypt(encrypted: String, deviceId: String): String
}

/** Device IDs are authenticated data: moving a saved ciphertext to another TV cannot decrypt it. */
internal class AesGcmSonyTvCredentialCipher(private val key: () -> SecretKey) : SonyTvCredentialCipher {
    override fun encrypt(plain: String, deviceId: String): String {
        val encryptor = Cipher.getInstance("AES/GCM/NoPadding")
        encryptor.init(Cipher.ENCRYPT_MODE, key())
        encryptor.updateAAD(deviceId.toByteArray(Charsets.UTF_8))
        val encrypted = encryptor.doFinal(plain.toByteArray(Charsets.UTF_8))
        check(encryptor.iv.size == 12)
        return "1:" + encode(encryptor.iv) + ":" + encode(encrypted)
    }

    override fun decrypt(encrypted: String, deviceId: String): String {
        require(encrypted.length <= 32 * 1024)
        val parts = encrypted.split(':')
        require(parts.size == 3 && parts[0] == "1")
        val iv = Base64.getDecoder().decode(parts[1])
        val data = Base64.getDecoder().decode(parts[2])
        require(iv.size == 12 && data.size >= 16)
        val decryptor = Cipher.getInstance("AES/GCM/NoPadding")
        decryptor.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        decryptor.updateAAD(deviceId.toByteArray(Charsets.UTF_8))
        return decryptor.doFinal(data).toString(Charsets.UTF_8)
    }

    private fun encode(data: ByteArray): String = Base64.getEncoder().encodeToString(data)
}

private val sonyTvKeyLock = Any()
private fun sonyTvConnectionKey(): SecretKey = synchronized(sonyTvKeyLock) {
    val alias = "lami_sony_tv_connection_v1"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(false)
            .build())
    }.generateKey()
}
